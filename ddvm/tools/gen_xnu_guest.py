#!/usr/bin/env python3
import struct
from pathlib import Path

def movz(rd, imm, hw=0):
    return 0xD2800000 | (hw << 21) | ((imm & 0xFFFF) << 5) | rd

def movk(rd, imm, hw=0):
    return 0xF2800000 | (hw << 21) | ((imm & 0xFFFF) << 5) | rd

def mov64(rd, val):
    out = [movz(rd, val & 0xFFFF, 0)]
    for hw in range(1, 4):
        part = (val >> (16 * hw)) & 0xFFFF
        if part:
            out.append(movk(rd, part, hw))
    return out

def str_w(rt, rn, imm=0):
    return 0xB9000000 | ((imm & 0xFFF) << 10) | (rn << 5) | rt

def mrs_key(key, rt):
    op0 = (key >> 16) & 3
    op1 = (key >> 12) & 7
    crn = (key >> 8) & 15
    crm = (key >> 4) & 15
    op2 = key & 7
    enc = (op0 << 14) | (op1 << 11) | (crn << 7) | (crm << 3) | op2
    return 0xD5300000 | (enc << 5) | rt

def hlt():
    return 0xD4400000

code = []
code += mov64(2, 0x09000000)
for ch in b"XNUBOOT\n":
    code += mov64(0, ch)
    code += [str_w(0, 2, 0)]
code += [mrs_key(0x30000, 3)]
code += mov64(2, 0x09000000)
for ch in b"IDOK\n":
    code += mov64(0, ch)
    code += [str_w(0, 2, 0)]
code += [hlt()]

out = Path(__file__).resolve().parents[1] / "guest" / "xnuboot.bin"
with out.open("wb") as f:
    for i in code:
        f.write(struct.pack("<I", i))
print("wrote", out, len(code) * 4)
