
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
    # official UMOV Wt, Vn.b[idx]: base 0x0E013C00, imh5 field = 1 for byte
    # (verified with clang: umov w9, v2.b[0] = 0x0E013C49)
    return 0x0E013C00 | (vn << 5) | rt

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
    code.append(str_x(9, 27, 8))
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
code.append(hlt())
out_path = Path(__file__).resolve().parents[1] / "guest" / "simd.bin"
out_path.write_bytes(b"".join(struct.pack("<I", w) for w in code))
print("wrote simd.bin", len(code)*4)
