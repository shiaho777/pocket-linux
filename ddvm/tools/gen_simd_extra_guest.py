
"""SIMD 3same-extra guest: SSHL/USHL per-lane shift + SQDMULH/SQRDMULH/
SQRDMLAH/SQRDMLSH doubling multiplies.

Expected values are a FNV-1a hash over all result vectors, computed
natively on the arm64 host via simd_extra_ref.c (recompiled by the
generator when needed). The guest performs the identical computation
with raw encodings; the harness expects 'P'.
"""
import struct, subprocess, sys, os
from pathlib import Path

TOOLS = Path(__file__).resolve().parent
REF_SRC = TOOLS / "simd_extra_ref.c"
REF_BIN = Path("/tmp/simd_extra_ref")

_asm_cache = {}

def asm1(src):
    """Assemble one instruction with clang and return its 32-bit encoding."""
    if src in _asm_cache:
        return _asm_cache[src]
    pf = Path("/tmp/_agen")
    (pf.with_suffix(".s")).write_text(src + "\n")
    cc = os.environ.get("DD_CLANG") or "/Applications/Xcode.app/Contents/Developer/Toolchains/XcodeDefault.xctoolchain/usr/bin/clang"
    r = subprocess.run([cc, "-target", "aarch64-none-elf", "-march=armv8.6a", "-c",
                        str(pf.with_suffix(".s")), "-o", str(pf.with_suffix(".o"))],
                       capture_output=True, text=True, env={**os.environ, "TOOLCHAINS": ""})
    if r.returncode:
        sys.exit("assemble failed for %r:\n%s" % (src, r.stderr))
    od = os.environ.get("DD_OBJDUMP") or cc.replace("/clang", "/llvm-objdump")
    out = subprocess.run([od, "-d", str(pf.with_suffix(".o"))], capture_output=True, text=True).stdout
    for line in out.splitlines():
        # objdump line: "      0: 1100c129 \tadd\tw9, w9, #48"
        # split off the mnemonic first — "add"/"b.ls" parse as hex digits!
        head = line.split("\t")[0].split()
        if len(head) >= 2 and head[0].endswith(":"):
            try:
                w = int(head[1], 16)
                _asm_cache[src] = w
                return w
            except ValueError:
                continue
    sys.exit("no encoding found for %r in:\n%s" % (src, out))

def build_ref():
    # Same toolchain resolution as asm1(): honor DD_CLANG and clear TOOLCHAINS
    # so a stale swiftly/Xcode toolchain override can't break the host build.
    cc = os.environ.get("DD_CLANG") or "cc"
    env = {**os.environ, "TOOLCHAINS": ""}
    # An explicit clang path (CI's DD_CLANG) has no default sysroot — pin the
    # macOS SDK like check.sh does, or host headers (stdio.h) are not found.
    sdk_flags = []
    if sys.platform == "darwin":
        sdk = subprocess.run(["xcrun", "--show-sdk-path"],
                             capture_output=True, text=True, env=env)
        if sdk.returncode == 0 and sdk.stdout.strip():
            sdk_flags = ["-isysroot", sdk.stdout.strip()]
    r = subprocess.run([cc, "-O2", "-arch", "arm64", *sdk_flags, str(REF_SRC), "-o", str(REF_BIN)],
                       capture_output=True, text=True, env=env)
    if r.returncode:
        sys.exit("native reference build failed:\n" + r.stderr)
    out = subprocess.run([str(REF_BIN)], capture_output=True, text=True)
    return int(out.stdout.strip(), 16)

EXPECT = build_ref()

def movz(rd, imm, hw=0): return 0xD2800000 | (hw << 21) | ((imm & 0xFFFF) << 5) | rd
def movk(rd, imm, hw=0): return 0xF2800000 | (hw << 21) | ((imm & 0xFFFF) << 5) | rd
def mov_const(rd, val):
    out = [movz(rd, val & 0xFFFF)]
    for hw in (1, 2, 3):
        out.append(movk(rd, (val >> (16 * hw)) & 0xFFFF, hw))
    return out
def strb(rt, rn, imm=0): return 0x39000000 | ((imm & 0xFFF) << 10) | (rn << 5) | rt
def str_x(rt, rn, off=0): return 0xF9000000 | (((off >> 3) & 0xFFF) << 10) | (rn << 5) | rt
def ldr_q(rt, rn, imm=0): return 0x3DC00000 | ((imm & 0xFFF) << 10) | (rn << 5) | rt
def hlt(): return 0xD4400000

# Scalar encodings verified with clang: eor x26,x26,x9 = CA09035A,
# mul x26,x26,x25 = 9B197F5A, cmp x26,x9 = EB09035F.
EOR_X26_X9 = 0xCA09035A
MUL_X26_X25 = 0x9B197F5A
CMP_X26_X9 = 0xEB09035F

# Q=1 SIMD encodings verified with clang:
SSHL_H = 0x4E614400; USHL_H = 0x6E614400
SSHL_S = 0x4EA14400; USHL_S = 0x6EA14400
SQDMULH_H = 0x4E62B420; SQRDMULH_H = 0x6E62B420
SQRDMLAH_H = 0x6E428420; SQRDMLSH_H = 0x6E428C20
SQDMULH_S = 0x4EA2B420; SQRDMULH_S = 0x6EA2B420
SQRDMLAH_S = 0x6E828420; SQRDMLSH_S = 0x6E828C20

def op3(base, rd, rn, rm):
    # The base encodings come from clang with concrete Rm/Rn/Rd operands —
    # mask them out before OR-ing in our values (OR alone merges bitfields).
    return (base & ~0x1F03FF) | (rm << 16) | (rn << 5) | rd

def umov_d(rt, vn, idx):
    return 0x4E083C09 | (idx << 20) | (vn << 5) | rt  # 4E083C09 / 4E183C09

code = [movz(28, 0), movk(28, 0x900, 1),        # x28 = UART 0x09000000
        movz(27, 0), movk(27, 0x8100, 1)]      # x27 = scratch 0x81000000

def load_vec(vreg, data16):
    lo = int.from_bytes(data16[:8], 'little')
    hi = int.from_bytes(data16[8:], 'little')
    code.extend(mov_const(9, lo))
    code.append(str_x(9, 27, 0))
    code.extend(mov_const(9, hi))
    code.append(str_x(9, 27, 8))
    code.append(ldr_q(vreg, 27, 0))

def pack_h(vals):
    return struct.pack('<8h', *vals)

def pack_s(vals):
    return struct.pack('<4i', *vals)

# hash state x26 = FNV offset basis; prime x25
code.extend(mov_const(26, 0xcbf29ce484222325))
code.extend(mov_const(25, 0x100000001b3))

def mix(vreg):
    code.append(umov_d(9, vreg, 0))
    code.append(EOR_X26_X9)
    code.append(MUL_X26_X25)
    code.append(umov_d(9, vreg, 1))
    code.append(EOR_X26_X9)
    code.append(MUL_X26_X25)

# --- stage 1: SSHL/USHL 8h ---
sa = pack_h([0x0001, -0x8000, -2, 0x00FF, 0x7FFF, -0x7FFF, 0x0100, 0x0010])
sb = pack_h([1, 1, 1, -1, -1, 8, 15, -16])
load_vec(0, sa); load_vec(1, sb)
code.append(op3(SSHL_H, 4, 0, 1))
code.append(op3(USHL_H, 5, 0, 1))

# --- stage 2: SSHL/USHL 4s ---
wa = pack_s([1, -0x80000000, 0x7FFFFFFF, 0x40000000])
wb = pack_s([31, -31, 1, -32])
load_vec(0, wa); load_vec(1, wb)
code.append(op3(SSHL_S, 6, 0, 1))
code.append(op3(USHL_S, 7, 0, 1))

# --- stage 3: multiply family 8h ---
ma = pack_h([0x0100, 0x7FFF, -0x8000, 0x00FF, 0x0101, 0x0010, -1, 0x4000])
mb = pack_h([0x0100, 0x7FFF, -0x8000, 0x0100, 0x0101, 0x0100, -1, 0x0002])
load_vec(0, ma); load_vec(1, mb)
code.append(op3(SQDMULH_H, 8, 0, 1))
code.append(op3(SQRDMULH_H, 9, 0, 1))
acc = pack_h([0x0001, 0x7FFF, -0x8000, 0x0100, 0x0002, 0x0010, 0x7FFE, 0x0004])
load_vec(10, acc)
code.append(op3(SQRDMLAH_H, 10, 0, 1))   # v10 = acc + round(2ab>>16)
load_vec(11, acc)
code.append(op3(SQRDMLSH_H, 11, 0, 1))    # v11 = acc - round(2ab>>16)

# --- stage 4: multiply family 4s ---
wa2 = pack_s([0x00010000, 0x7FFFFFFF, -0x80000000, 0x40000000])
wb2 = pack_s([0x00010000, 0x7FFFFFFF, -0x80000000, 0x00000002])
load_vec(0, wa2); load_vec(1, wb2)
code.append(op3(SQDMULH_S, 12, 0, 1))
code.append(op3(SQRDMULH_S, 13, 0, 1))
wacc = pack_s([1, 0x7FFFFFFF, -0x80000000, 4])
load_vec(14, wacc)
code.append(op3(SQRDMLAH_S, 14, 0, 1))
load_vec(15, wacc)
code.append(op3(SQRDMLSH_S, 15, 0, 1))

# hash all results in the reference program's order
for r in range(4, 16):
    mix(r)

# compare x26 with EXPECT; print P or F — or, in debug mode (SIMD_EXTRA_DEBUG),
# print the computed hash as 16 hex chars to diff against the native value.
if os.environ.get("SIMD_EXTRA_DEBUG"):
    # Print each result vector as 32 hex chars (MSB-first per d-word),
    # then the final hash — diff against simd_extra_ref.c / refdump.
    def hex_print_reg():
        for k in range(16):
            sh = 60 - 4 * k
            code.append(asm1(f"lsr x9, x26, #{sh}"))
            code.append(asm1("and w9, w9, #15"))
            code.append(asm1("add w9, w9, #48"))
            code.append(asm1(f"cmp w9, #58"))
            code.append(asm1("b.lo 8"))
            code.append(asm1("add w9, w9, #39"))
            code.append(asm1("strb w9, [x28]"))
    # v4..v15 results, v0/v1 inputs
    for r in list(range(4, 16)) + [0, 1]:
        for half in (0, 1):
            code.append(asm1(f"umov x9, v{r}.d[{half}]"))
            code.append(asm1("mov x26, x9"))
            hex_print_reg()
        code.append(movz(0, ord('\n')))
        code.append(strb(0, 28, 0))
    code.append(movz(0, ord('H'))
                if False else asm1("mov x0, #72"))  # 'H' marker
    code.append(strb(0, 28, 0))
    code.append(movz(0, ord('\n')))
    code.append(strb(0, 28, 0))
    code.append(hlt())
else:
    code.extend(mov_const(9, EXPECT))
    code.append(asm1("cmp x26, x9"))
    code.append(asm1("b.ne 24"))
    code.append(movz(0, ord('P')))
    code.append(strb(0, 28, 0))
    code.append(movz(0, ord('\n')))
    code.append(strb(0, 28, 0))
    code.append(hlt())
    code.append(movz(0, ord('F')))
    code.append(strb(0, 28, 0))
    code.append(movz(0, ord('\n')))
    code.append(strb(0, 28, 0))
    code.append(hlt())

out_path = Path(__file__).resolve().parents[1] / "guest" / "simd_extra.bin"
out_path.write_bytes(b"".join(struct.pack("<I", w) for w in code))
print("wrote simd_extra.bin (expect hash %016x)" % EXPECT)
