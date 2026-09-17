
import struct
from pathlib import Path

def movz(rd, imm, hw=0): return 0xD2800000 | (hw << 21) | ((imm & 0xFFFF) << 5) | rd
def movk(rd, imm, hw=0): return 0xF2800000 | (hw << 21) | ((imm & 0xFFFF) << 5) | rd
def strb(rt, rn, imm=0): return 0x39000000 | ((imm & 0xFFF) << 10) | (rn << 5) | rt
def str_x(rt, rn, imm=0): return 0xF9000000 | ((imm & 0xFFF) << 10) | (rn << 5) | rt
def hlt(): return 0xD4400000
def ldr_q(rt, rn, imm=0): return 0x3DC00000 | ((imm & 0xFFF) << 10) | (rn << 5) | rt

OP = {
 "cmhi": 0x6E213400, "cmhs": 0x6E213C00, "cmgt": 0x4E213400, "cmge": 0x4E213C00,
 "cmeq": 0x6E218C00, "cmtst": 0x4E218C00, "and": 0x4E211C00, "orr": 0x4EA11C00,
 "eor": 0x6E211C00, "bic": 0x4E611C00, "bsl": 0x6E611C00, "bit": 0x6EA11C00,
 "bif": 0x6EE11C00, "add": 0x4E218400, "sub": 0x6E218400,
 "umin": 0x6E216C00, "umax": 0x6E216400, "smin": 0x4E216C00, "smax": 0x4E216400,
}
def op_enc(name, vd, vn, vm):
    return (OP[name] & ~0x1F03FF) | (vm << 16) | (vn << 5) | vd
def umov(rt, vn, idx):
    # UMOV Wt, Vn.b[idx]: imm5 = (idx<<1)|1  (clang: umov w9,v2.b[8]=0x0E113C49)
    return 0x0E003C00 | (((idx << 1) | 1) << 16) | (vn << 5) | rt

code = [movz(28, 0), movk(28, 0x900, 1), movz(27, 0), movk(27, 0x8100, 1)]

def load_vec(vreg, pat):
    lo = int.from_bytes(pat[:8], 'little'); hi = int.from_bytes(pat[8:], 'little')
    code.append(movz(9, lo & 0xFFFF))
    for hw in (1,2,3):
        code.append(movk(9, (lo >> (16*hw)) & 0xFFFF, hw))
    code.append(str_x(9, 27, 0))
    code.append(movz(9, hi & 0xFFFF))
    for hw in (1,2,3):
        code.append(movk(9, (hi >> (16*hw)) & 0xFFFF, hw))
    code.append(str_x(9, 27, 1))  # STR X scales imm12 by 8 -> [x27+8]
    code.append(ldr_q(vreg, 27, 0))

def out(ch):
    code.append(movz(0, ord(ch))); code.append(strb(0, 28, 0))

def out_digit(vreg, idx):
    code.append(umov(9, vreg, idx))
    code.append(0x1100C120)  # add w0, w9, #0x30 (imm12=0x30, rn=9, rd=0)
    code.append(strb(0, 28, 0))

v0 = bytes([1,2,3,4,5,6,7,8,9,10,11,12,13,14,15,16])
v1 = bytes([4]*16)
load_vec(0, v0)
load_vec(1, v1)
cases = [("add","5"),("cmhi","0"),("orr","5"),("and","4"),("eor","5"),
         ("umin","1"),("umax","4"),("cmeq","0"),("cmtst","0"),("cmgt","0"),
         ("sub","D"),("bic","3")]
for name, expect in cases:
    code.append(op_enc(name, 2, 0, 1))
    out_digit(2, 0)
out("\n")

# TBL .8b with a 4-register table: the table always spans len*16 bytes (all
# 16 bytes of each register) — only the result is 8 bytes when Q=0. This is
# XNU's vm_map B-tree slot search (dup v0.2d / ld1 {v16..v19.2d} / cmhi .2d /
# tbl v.8b / clz>>3): selector bytes 38 30 28 20 18 10 08 00 address slots
# 7..0 via bytes 56..0, so the predicate in v17 lane 0 must be found at
# table byte 16, not byte 8. Expected slot index: 2.
code += [
    0x6F00E410,  # movi v16.2d, #0
    0x6F00E411,  # movi v17.2d, #0
    0x6F00E412,  # movi v18.2d, #0
    0x6F00E413,  # movi v19.2d, #0
    0x6F00E431,  # movi v17.2d, #0xff        (slot-2 predicate byte)
]
code += [
    movz(9, 0x3038, 0), movk(9, 0x2028, 1),
    movk(9, 0x1018, 2), movk(9, 0x0008, 3),  # x9 = 38 30 28 20 18 10 08 00 (LE)
    0x4E080D21,  # dup v1.2d, x9
    0x0E016202,  # tbl v2.8b, {v16.16b-v19.16b}, v1.8b
    0x9E66004A,  # fmov x10, d2
    0xDAC0114B,  # clz x11, x10
    0xD343FD6B,  # lsr x11, x11, #3  -> slot index
    0x1100C160,  # add w0, w11, #0x30
    strb(0, 28, 0),
]

# SSHLL/USHLL long shift (lanes widen 2x, src low/high half by Q) — XNU's
# SIMD helpers hit 'sshll v.2d, v.2s, #0' (0x0F20A400) late in boot.
# Encodings verified with clang: sshll=0x0F20A402, sshll#4=0x0F24A402,
# ushll=0x2F20A462, sshll2=0x4F23A402.
load_vec(3, bytes([0x80,0xFF,0xFF,0xFF, 0x07,0,0,0] + [0]*8))  # v3.s0 = -128
code += [
    0x0F20A402,  # sshll v2.2d, v0.2s, #0  -> d0=0x04030201, d1=0x08070605
]
out_digit(2, 0)   # 0x01 -> '1'
out_digit(2, 8)   # 0x05 -> '5'
code += [
    0x2F20A462,  # ushll v2.2d, v3.2s, #0  -> d0=0x00000000FFFFFF80 (zext)
]
out_digit(2, 7)   # 0x00 -> '0'
code += [
    0x0F20A462,  # sshll v2.2d, v3.2s, #0  -> d0=0xFFFFFFFFFFFFFF80 (sext)
]
out_digit(2, 7)   # 0xFF -> 0x2F '/'
code += [
    0x0F24A402,  # sshll v2.2d, v0.2s, #4  -> d0=0x40302010
]
out_digit(2, 1)   # 0x20 -> 'P'
code += [
    0x4F23A402,  # sshll2 v2.2d, v0.4s, #3 -> d0=0x0C0B0A09<<3=0x60585048
]
out_digit(2, 0)   # 0x48 -> 'x'
code.append(hlt())
out_path = Path(__file__).resolve().parents[1] / "guest" / "simd.bin"
out_path.write_bytes(b"".join(struct.pack("<I", w) for w in code))
print("wrote simd.bin", len(code)*4)
