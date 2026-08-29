#!/usr/bin/env python3
import struct
from pathlib import Path
from asmutil import *

SCRATCH = 0x81000000
UART = 0x09000000

ESZ = {"b": 0, "h": 1, "s": 2, "d": 3}
Q = {"8b": 0, "4h": 0, "2s": 0, "16b": 1, "8h": 1, "4s": 1, "2d": 1}


def _l(arr):
    return ESZ[arr[-1]]


def movi_arr(rd, imm, arr="16b", sh=None, mvni=False):
    base = {
        ("16b", None): 0x4F00E400, ("8b", None): 0x0F00E400,
        ("8h", None): 0x4F008400, ("4h", None): 0x0F008400,
        ("4s", None): 0x4F000400, ("2s", None): 0x0F000400,
        ("4s", 8): 0x4F002400, ("4s", 16): 0x4F004400,
        ("8h", 8): 0x4F00A400,
    }[(arr, sh)]
    if mvni:
        base |= 1 << 29
    return base | (((imm >> 5) & 7) << 16) | ((imm & 0x1F) << 5) | rd


def dup_gen(rd, rn, arr):
    return 0x0E000C00 | (Q[arr] << 30) | ((1 << _l(arr)) << 16) | (rn << 5) | rd


def dup_el(rd, rn, idx, arr):
    l = _l(arr)
    return 0x0E000400 | (Q[arr] << 30) | ((((idx << (l + 1)) | (1 << l))) << 16) | (rn << 5) | rd


def umov(rd, rn, idx, arr):
    l = _l(arr)
    return 0x0E003C00 | (Q[arr] << 30) | ((((idx << (l + 1)) | (1 << l))) << 16) | (rn << 5) | rd


def smov(rd, rn, idx, arr, x=True):
    l = _l(arr)
    return 0x0E002C00 | ((1 << 30) if x else 0) | ((((idx << (l + 1)) | (1 << l))) << 16) | (rn << 5) | rd


def ins_gen(rd, idx, rn, arr):
    l = _l(arr)
    return 0x4E001C00 | ((((idx << (l + 1)) | (1 << l))) << 16) | (rn << 5) | rd


def vec3(op, rd, rn, rm_, arr):
    u = {"add": 0, "sub": 1, "cmtst": 0, "cmeq": 1}[op]
    tail = {"add": 0x8400, "sub": 0x8400, "cmtst": 0x8C00, "cmeq": 0x8C00}[op]
    base = (0x4E208400 if op in ("add", "sub") else (0x4E208C00 if not u else 0x6E208C00))
    if op == "sub":
        base = 0x6E208400
    return base | (Q[arr] << 30) | (ESZ[arr[-1]] << 22) | (rm_ << 16) | (rn << 5) | rd


def vec_sh(kind, rd, rn, shift, arr):
    esize = 8 << _l(arr)
    if kind == "shl":
        immh_immb = esize + shift
        base = 0x0F005400
    elif kind == "sshr":
        immh_immb = 2 * esize - shift
        base = 0x0F000400
    else:
        immh_immb = 2 * esize - shift
        base = 0x2F000400
    return base | (Q[arr] << 30) | ((immh_immb & 0x7F) << 16) | (rn << 5) | rd


def cmeq_z(rd, rn, arr):
    return 0x0E209800 | (Q[arr] << 30) | (ESZ[arr[-1]] << 22) | (rn << 5) | rd


def simd_ls(op, w, xd, rn, imm=0, kind="imm"):
    info = {
        "str": {("q", "imm"): 0x3D800000, ("d", "imm"): 0xFD000000,
                ("q", "post"): 0x3C800400, ("q", "pre"): 0x3CC00C00},
        "ldr": {("q", "imm"): 0x3DC00000, ("d", "imm"): 0xFD400000,
                ("s", "imm"): 0xBD400000, ("h", "imm"): 0x7D400000, ("b", "imm"): 0x3D400000,
                ("q", "post"): 0x3CC00400, ("q", "pre"): 0x3CC00C00 | (1 << 22)},
    }
    base = info[op][(w, kind)]
    if kind == "imm":
        scale = {"q": 4, "d": 3, "s": 2, "h": 1, "b": 0}[w]
        return base | ((imm >> scale) << 10) | (rn << 5) | xd
    m = 1 if kind == "post" else 3
    return base | ((imm & 0x1FF) << 12) | (m << 10) | (rn << 5) | xd


def ldp_stp(op, rt, rt2, rn, imm=0, fmt="q"):
    opc = {"s": 0, "d": 1, "q": 2}[fmt]
    sh = {0: 2, 1: 3, 2: 4}[opc]
    return (opc << 30) | 0x2C000000 | (2 << 23) | ((1 if op == "ldp" else 0) << 22) \
        | (((imm >> sh) & 0x7F) << 15) | (rt2 << 10) | (rn << 5) | rt


def ldr_lit(rt, imm19, fmt="d"):
    opc = {"s": 0, "d": 1, "q": 2}[fmt]
    return (opc << 30) | 0x1C000000 | ((imm19 & 0x7FFFF) << 5) | rt


def fp2(op, rd, rn, rm_, d=False):
    opc = {"fmul": 0, "fdiv": 1, "fadd": 2, "fsub": 3, "fmax": 4, "fmin": 5}[op]
    return 0x1E200800 | ((1 if d else 0) << 22) | (rm_ << 16) | (opc << 12) | (2 << 10) | (rn << 5) | rd


def fp1(key, rd, rn, d=False):
    return 0x1E200000 | ((1 if d else 0) << 22) | ((key >> 1) << 16) | ((key & 1) << 15) \
        | (0x10 << 10) | (rn << 5) | rd


def fmov_imm(rd, val, d=False):
    import math
    t = 1 if d else 0
    f = float(val)
    sign = 0
    if f < 0:
        sign = 0x80
        f = -f
    e = int(math.floor(math.log2(f)))
    frac = f / (2.0 ** e) - 1.0
    imm8 = sign | (((e - 1) & 7) << 4) | int(round(frac * 16))
    return 0x1E201000 | (t << 22) | (1 << 21) | (imm8 << 13) | rd


def fcmp(rn, rm_=None, d=False):
    if rm_ is None:
        return 0x1E202000 | ((1 if d else 0) << 22) | (1 << 21) | (8 << 5) | rn
    return 0x1E202000 | ((1 if d else 0) << 22) | (1 << 21) | (rm_ << 16) | (rn << 5)


def cvtf(op, rd, rn, d=False, sf=True):
    opn = {"scvtf": 2, "ucvtf": 3, "fcvtzs": 24, "fcvtzu": 25}[op]
    return ((1 if sf else 0) << 31) | 0x1E200000 | ((1 if d else 0) << 22) | (1 << 21) \
        | (opn << 16) | (rn << 5) | rd


def fcvt(rd, rn, to_d=False):
    src_d = not to_d
    o = 3 if to_d else 1
    return 0x1E200000 | ((1 if src_d else 0) << 22) | (1 << 21) | (2 << 16) | (o << 14) \
        | (0x10 << 10) | (rn << 5) | rd


def fcsel(rd, rn, rm_, cond, d=False):
    return 0x1E200C00 | ((1 if d else 0) << 22) | (rm_ << 16) | (cond << 12) | (rn << 5) | rd


def b_cond(off, cond):
    return 0x54000000 | ((off & 0x7FFFF) << 5) | cond


def cmp_x(rn, rm_):
    return 0xEB000000 | (rm_ << 16) | (rn << 5) | 31


EQ, NE, LT, GT, LE = 0, 1, 10, 12, 13

code = []
fails = []


def out(ch):
    code.extend(mov64(0, ord(ch)))
    code.append(str_w(0, 28, 0))


def to_fail(cond):
    fails.append((len(code), cond))
    code.append(b_cond(0, cond))


def check_eq(xreg, expect):
    code.extend(mov64(9, expect))
    code.append(cmp_x(xreg, 9))
    to_fail(NE)


code.extend(mov64(20, SCRATCH))
code.extend(mov64(28, UART))

code.extend(mov64(1, 0x77))
code.append(dup_gen(0, 1, "16b"))
code.append(umov(10, 0, 5, "16b"))
check_eq(10, 0x77)

code.extend(mov64(1, 0x1234))
code.append(ins_gen(0, 1, 1, "s"))
code.append(dup_el(1, 0, 1, "4s"))
code.append(umov(10, 1, 3, "4s"))
check_eq(10, 0x1234)

code.extend([movi_arr(0, 0x10, "16b"), movi_arr(1, 0x22, "16b")])
code.append(vec3("add", 2, 0, 1, "16b"))
code.append(umov(10, 2, 7, "16b"))
check_eq(10, 0x32)

code.extend(mov64(1, 0x1000))
code.append(ins_gen(1, 0, 1, "s"))
code.extend(mov64(1, 0x0345))
code.append(ins_gen(1, 1, 1, "s"))
code.extend(mov64(1, 0x0345))
code.append(ins_gen(0, 0, 1, "s"))
code.extend(mov64(1, 0))
code.append(ins_gen(0, 1, 1, "s"))
code.append(vec3("sub", 2, 1, 0, "2s"))
code.append(umov(10, 2, 0, "2s"))
check_eq(10, 0x1000 - 0x0345)

code.extend(mov64(1, 0x00FF))
code.append(dup_gen(0, 1, "8h"))
code.append(movi_arr(1, 1, "8h"))
code.append(vec3("add", 2, 0, 1, "8h"))
code.append(umov(10, 2, 3, "8h"))
check_eq(10, 0x100)

code.extend(mov64(1, 0x40000000))
code.append(dup_gen(0, 1, "4s"))
code.append(vec_sh("sshr", 2, 0, 4, "4s"))
code.append(umov(10, 2, 2, "4s"))
check_eq(10, 0x04000000)

code.extend(mov64(1, 0xF0000000))
code.append(dup_gen(0, 1, "4s"))
code.append(vec_sh("sshr", 2, 0, 4, "4s"))
code.append(umov(10, 2, 0, "4s"))
check_eq(10, 0xFF000000)

code.extend(mov64(1, 0xAA))
code.append(dup_gen(0, 1, "16b"))
code.append(vec_sh("ushr", 2, 0, 1, "16b"))
code.append(umov(10, 2, 9, "16b"))
check_eq(10, 0x55)

code.extend(mov64(1, 0x0080))
code.append(dup_gen(0, 1, "8h"))
code.append(vec_sh("shl", 2, 0, 1, "8h"))
code.append(umov(10, 2, 1, "8h"))
check_eq(10, 0x0100)

code.append(movi_arr(0, 0xFF, "16b"))
code.extend(mov64(1, 0))
code.append(ins_gen(0, 3, 1, "b"))
code.append(cmeq_z(2, 0, "16b"))
code.append(umov(10, 2, 3, "16b"))
check_eq(10, 0xFF)
code.append(umov(10, 2, 4, "16b"))
check_eq(10, 0)

code.extend(mov64(1, 0xF0))
code.append(dup_gen(0, 1, "16b"))
code.extend(mov64(1, 0x18))
code.append(dup_gen(1, 1, "16b"))
code.append(vec3("cmtst", 2, 0, 1, "16b"))
code.append(umov(10, 2, 0, "16b"))
check_eq(10, 0xFF)

code.append(movi_arr(0, 0x5A, "4s", sh=8))
code.append(umov(10, 0, 2, "4s"))
check_eq(10, 0x5A00)

code.append(movi_arr(0, 0x00, "4s", mvni=True))
code.append(umov(10, 0, 1, "4s"))
check_eq(10, 0xFFFFFFFF)

code.extend(mov64(1, 0x80))
code.append(dup_gen(0, 1, "16b"))
code.append(smov(10, 0, 0, "16b"))
check_eq(10, 0xFFFFFFFFFFFFFF80)

code.extend(mov64(1, 0xDEADBEEFCAFE0000))
code.append(dup_gen(0, 1, "2d"))
code.append(simd_ls("str", "q", 0, 20, 0))
code.append(simd_ls("ldr", "q", 0, 20, 0))
code.append(ldr_x(10, 20, 0))
check_eq(10, 0xDEADBEEFCAFE0000)

code.extend(mov64(1, 0x1111222233334444))
code.append(dup_gen(0, 1, "2d"))
code.extend(mov64(2, 0x5555666677778888))
code.append(dup_gen(1, 2, "2d"))
code.append(ldp_stp("stp", 0, 1, 20, 0x40))
code.append(ldp_stp("ldp", 2, 3, 20, 0x40))
code.append(ldr_x(10, 20, 0x40 // 8))
check_eq(10, 0x1111222233334444)
code.append(ldr_x(10, 20, 0x50 // 8))
check_eq(10, 0x5555666677778888)

code.extend(mov64(1, 0x123456789ABCDEF0))
code.append(dup_gen(0, 1, "2d"))
code.append(simd_ls("str", "d", 0, 20, 0x100))
code.append(simd_ls("ldr", "b", 0, 20, 0x100))
code.append(umov(10, 0, 0, "16b"))
check_eq(10, 0xF0)
code.append(umov(10, 0, 1, "16b"))
check_eq(10, 0)

code.extend([fmov_imm(0, 2.0, d=True), fmov_imm(1, 1.0, d=True)])
code.append(fp2("fadd", 2, 0, 1, d=True))
code.append(cvtf("fcvtzs", 10, 2, d=True, sf=True))
check_eq(10, 3)

code.extend(mov64(1, 25))
code.append(cvtf("scvtf", 0, 1, d=False, sf=False))
code.append(fmov_imm(1, 2.0, d=False))
code.append(fp2("fmul", 2, 0, 1, d=False))
code.append(cvtf("fcvtzs", 10, 2, d=False, sf=False))
check_eq(10, 50)

code.extend([fmov_imm(0, 7.0, d=True), fmov_imm(1, 2.0, d=True)])
code.append(fp2("fdiv", 2, 0, 1, d=True))
code.append(cvtf("fcvtzs", 10, 2, d=True, sf=True))
check_eq(10, 3)

code.append(fmov_imm(0, 4.0, d=True))
code.append(fp1(3, 1, 0, d=True))
code.append(cvtf("fcvtzs", 10, 1, d=True, sf=True))
check_eq(10, 2)

code.append(fmov_imm(0, 5.5, d=True))
code.append(fp1(2, 1, 0, d=True))
code.append(cvtf("fcvtzs", 10, 1, d=True, sf=True))
check_eq(10, -5)

code.append(fp1(1, 1, 1, d=True))
code.append(cvtf("fcvtzs", 10, 1, d=True, sf=True))
check_eq(10, 5)

code.extend([fmov_imm(0, 9.0, d=True), fmov_imm(1, 4.0, d=True)])
code.append(fp2("fmax", 2, 0, 1, d=True))
code.append(cvtf("fcvtzs", 10, 2, d=True, sf=True))
check_eq(10, 9)
code.append(fp2("fmin", 2, 0, 1, d=True))
code.append(cvtf("fcvtzs", 10, 2, d=True, sf=True))
check_eq(10, 4)

code.extend([fmov_imm(0, 2.0, d=True), fmov_imm(1, 1.0, d=True)])
code.append(fcmp(0, 1, d=True))
to_fail(LE)

code.append(fmov_imm(0, 1.5, d=True))
code.append(fcvt(1, 0, to_d=False))
code.append(fcvt(2, 1, to_d=True))
code.append(cvtf("fcvtzs", 10, 2, d=True, sf=True))
check_eq(10, 1)

code.extend([fmov_imm(0, 2.0, d=True), fmov_imm(1, 1.0, d=True)])
code.append(fcmp(0, 1, d=True))
code.append(fcsel(2, 0, 1, GT, d=True))
code.append(cvtf("fcvtzs", 10, 2, d=True, sf=True))
check_eq(10, 2)

code.append(b(3))
pi_lo = 0x51EB851F
pi_hi = 0x40091EB8
pool = len(code)
code.append(pi_lo)
code.append(pi_hi)
ldr_at = len(code)
code.append(ldr_lit(1, pool - ldr_at, fmt="d"))
code.append(cvtf("fcvtzs", 10, 1, d=True, sf=True))
check_eq(10, 3)

skip_fail = len(code)
code.append(b(0))
fail_pc = len(code)
for j, cond in fails:
    code[j] = b_cond(fail_pc - j, cond)
out("!")
out("\n")
code.append(hlt())
ok_pc = len(code)
code[skip_fail] = b(ok_pc - skip_fail)
out("P")
out("O")
out("K")
out("\n")
code.append(hlt())

out_path = Path(__file__).resolve().parents[1] / "guest" / "fp.bin"
out_path.write_bytes(b"".join(struct.pack("<I", w) for w in code))
print("wrote", out_path, len(code) * 4)
