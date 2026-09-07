#!/usr/bin/env python3
"""Extract kernelcache.release.<soc> from an Apple Restore IPSW over HTTP Range.

Dev utility for the ddvm real-kernel milestones (see ddvm/README.md M6).
Only the zip (EOCD + central directory) and the single kernelcache member are
downloaded — the multi-GB IPSW image itself is never fetched in full.

The extracted kernelcache is Apple proprietary: keep it out of the tree
(default output /tmp/kernelcache_vma2.bin) and never commit it.

Usage:
  python3 tools/fetch_real_kc.py                       # latest signed Mac16,7 IPSW
  python3 tools/fetch_real_kc.py --device Mac16,7 --member kernelcache.release.vma2
  python3 tools/fetch_real_kc.py --ipsw-url https://...ipsw --out /tmp/kc.bin
"""
import argparse
import io
import json
import os
import struct
import sys
import urllib.request
import zlib

UA = {"User-Agent": "ddvm-real-kc/1.0"}


def http_range(url, start, length):
    req = urllib.request.Request(url, headers={**UA, "Range": f"bytes={start}-{start + length - 1}"})
    with urllib.request.urlopen(req) as r:
        data = r.read()
    if len(data) != length:
        raise RuntimeError(f"short range read: got {len(data)}, want {length}")
    return data


def http_size(url):
    req = urllib.request.Request(url, headers={**UA, "Range": "bytes=0-0"})
    with urllib.request.urlopen(req) as r:
        cr = r.headers.get("Content-Range", "")
    # Content-Range: bytes 0-0/<total>
    return int(cr.rsplit("/", 1)[1])


def latest_signed_ipsw(device):
    with urllib.request.urlopen(urllib.request.Request(
            f"https://api.ipsw.me/v4/device/{device}?type=ipsw", headers=UA)) as r:
        meta = json.load(r)
    for fw in meta.get("firmwares", []):
        if fw.get("signed"):
            return fw["version"], fw["url"]
    raise RuntimeError(f"no signed IPSW for {device}")


def parse_eocd(url, tail):
    # EOCD record: PK\x05\x06, 22 bytes fixed + comment. Scan backwards and
    # validate that the record's comment length lands exactly on EOF — a bare
    # rfind can hit a lookalike signature inside compressed data.
    sig = b"PK\x05\x06"
    end = len(tail)
    while True:
        pos = tail.rfind(sig, 0, end)
        if pos < 0:
            raise RuntimeError("EOCD not found")
        if pos + 22 <= len(tail):
            comment_len = struct.unpack_from("<H", tail, pos + 20)[0]
            if pos + 22 + comment_len == len(tail):
                break
        end = pos
    (cd_total, cd_size, cd_off) = struct.unpack_from("<HII", tail, pos + 10)
    if cd_off == 0xFFFFFFFF or cd_size == 0xFFFFFFFF or cd_total == 0xFFFF:
        # ZIP64: the locator (PK\x06\x07) immediately precedes the EOCD.
        loc = tail.rfind(b"PK\x06\x07", 0, pos)
        if loc < 0:
            raise RuntimeError("ZIP64 locator not found")
        z64_off = struct.unpack_from("<Q", tail, loc + 8)[0]
        print(f"zip64 eocd @ {z64_off}")
        return zip64_eocd(url, z64_off)
    return cd_off, cd_size


def zip64_eocd(url, off):
    rec = http_range(url, off, 56)
    if rec[:4] != b"PK\x06\x06":
        raise RuntimeError("bad ZIP64 EOCD")
    cd_size = struct.unpack_from("<Q", rec, 40)[0]
    cd_off = struct.unpack_from("<Q", rec, 48)[0]
    return cd_off, cd_size


def zip64_extra(extra, want_usize, usize, csize, lho):
    # Extra field 0x0001 carries the real values, in order, only for fields
    # whose 32-bit slot was saturated.
    i = 0
    while i + 4 <= len(extra):
        tag, sz = struct.unpack_from("<HH", extra, i)
        body = extra[i + 4:i + 4 + sz]
        if tag == 0x0001:
            vals = []
            p = 0
            if usize == 0xFFFFFFFF:
                vals.append(("usize", struct.unpack_from("<Q", body, p)[0])); p += 8
            if csize == 0xFFFFFFFF:
                vals.append(("csize", struct.unpack_from("<Q", body, p)[0])); p += 8
            if lho == 0xFFFFFFFF:
                vals.append(("lho", struct.unpack_from("<Q", body, p)[0])); p += 8
            return dict(vals)
        i += 4 + sz
    return {}


def central_members(url, cd_off, cd_size):
    cd = http_range(url, cd_off, cd_size)
    members = {}
    p = 0
    while p + 46 <= len(cd):
        if cd[p:p + 4] != b"PK\x01\x02":
            break
        method = struct.unpack_from("<H", cd, p + 10)[0]
        csize = struct.unpack_from("<I", cd, p + 20)[0]
        usize = struct.unpack_from("<I", cd, p + 24)[0]
        nlen, elen, clen = struct.unpack_from("<HHH", cd, p + 28)
        lho = struct.unpack_from("<I", cd, p + 42)[0]
        name = cd[p + 46:p + 46 + nlen].decode("utf-8", "replace")
        extra = cd[p + 46 + nlen:p + 46 + nlen + elen]
        fix = zip64_extra(extra, usize, usize, csize, lho)
        members[name] = {
            "method": method,
            "csize": fix.get("csize", csize),
            "usize": fix.get("usize", usize),
            "lho": fix.get("lho", lho),
        }
        p += 46 + nlen + elen + clen
    return members


def fetch_member(url, m, out_path):
    lh = http_range(url, m["lho"], 30)
    if lh[:4] != b"PK\x03\x04":
        raise RuntimeError("bad local header")
    nlen, elen = struct.unpack_from("<HH", lh, 26)
    data_off = m["lho"] + 30 + nlen + elen
    csize, usize, method = m["csize"], m["usize"], m["method"]
    print(f"  member data @ {data_off} csize={csize} usize={usize} method={method}")
    buf = bytearray()
    step = 8 << 20
    got = 0
    while got < csize:
        n = min(step, csize - got)
        buf += http_range(url, data_off + got, n)
        got += n
        print(f"\r  fetched {got}/{csize} bytes", end="", flush=True)
    print()
    raw = bytes(buf)
    if method == 8:
        raw = zlib.decompress(raw, -15)
    elif method != 0:
        raise RuntimeError(f"unsupported zip method {method}")
    if len(raw) != usize:
        raise RuntimeError(f"size mismatch: {len(raw)} != {usize}")
    with open(out_path, "wb") as f:
        f.write(raw)
    print(f"wrote {out_path} ({len(raw)} bytes)")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--device", default="Mac16,7")
    ap.add_argument("--member", default="kernelcache.release.vma2")
    ap.add_argument("--ipsw-url")
    ap.add_argument("--out", default="/tmp/kernelcache_vma2.bin")
    args = ap.parse_args()

    url = args.ipsw_url
    if not url:
        ver, url = latest_signed_ipsw(args.device)
        print(f"{args.device}: latest signed = {ver}")
    print(f"ipsw: {url}")

    total = http_size(url)
    print(f"total size: {total / (1 << 30):.2f} GiB (range-fetching metadata only)")

    tail = http_range(url, max(0, total - (1 << 17)), min(total, 1 << 17))
    cd_off, cd_size = parse_eocd(url, tail)
    print(f"central directory @ {cd_off} size {cd_size}")

    members = central_members(url, cd_off, cd_size)
    if args.member not in members:
        kcs = sorted(n for n in members if n.startswith("kernelcache"))
        print("available kernelcaches:")
        for n in kcs:
            print(f"  {n} ({members[n]['usize']} bytes)")
        raise SystemExit(f"member {args.member!r} not found")
    fetch_member(url, members[args.member], args.out)


if __name__ == "__main__":
    main()
