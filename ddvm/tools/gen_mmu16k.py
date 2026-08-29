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

def msr_from_key(key, rt):
    op0 = (key >> 16) & 3
    op1 = (key >> 12) & 7
    crn = (key >> 8) & 15
    crm = (key >> 4) & 15
    op2 = key & 7
    enc = (op0 << 14) | (op1 << 11) | (crn << 7) | (crm << 3) | op2
    return 0xD5100000 | (enc << 5) | rt

def str_w(rt, rn, imm=0):
    return 0xB9000000 | ((imm & 0xFFF) << 10) | (rn << 5) | rt

def isb():
    return 0xD5033FDF

def hlt():
    return 0xD4400000

L0 = 0x80020000
DATA_VA = 0x80090000

code = []
code += mov64(1, L0)
code += [msr_from_key(0x30200, 1)]
code += mov64(1, 0x80843510)
code += [msr_from_key(0x30202, 1)]
code += mov64(1, 0x000004FF)
code += [msr_from_key(0x30A20, 1)]
code += mov64(1, 0x30C50839)
code += [msr_from_key(0x30100, 1)]
code += [isb()]
code += mov64(1, DATA_VA)
code += mov64(0, 0x53565531)
code += [str_w(0, 1, 0)]
code += [0xB9400021]
code += mov64(4, 0x53565531)
code += [0xEB04003F]
code += [0x54000261]
code += mov64(2, 0x09000000)
for ch in b"MMU1\n":
    code += mov64(0, ch)
    code += [str_w(0, 2, 0)]
code += [hlt()]
for ch in b"BAD\n":
    code += mov64(0, ch)
    code += [str_w(0, 2, 0)]
code += [hlt()]

out = Path(__file__).resolve().parents[1] / "guest" / "mmu16k.bin"
with out.open("wb") as f:
    for i in code:
        f.write(struct.pack("<I", i))
print("wrote", out, len(code) * 4)
