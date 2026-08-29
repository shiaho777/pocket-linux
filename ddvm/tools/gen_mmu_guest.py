#!/usr/bin/env python3
import struct
from pathlib import Path

def movz(rd, imm, hw=0):
    return 0xD2800000 | (hw << 21) | ((imm & 0xFFFF) << 5) | rd

def movk(rd, imm, hw=0):
    return 0xF2800000 | (hw << 21) | ((imm & 0xFFFF) << 5) | rd

def str_w(rt, rn, imm=0):
    return 0xB9000000 | ((imm & 0xFFF) << 10) | (rn << 5) | rt

def hlt():
    return 0xD4400000

code = []
code += [movz(1, 0), movk(1, 0x0900, 1)]
for ch in b"MMU\n":
    code += [movz(0, ch), str_w(0, 1, 0)]
# ALU padding for JIT block packing
for i in range(8):
    code += [movz(2, i), movk(2, 0x1234, 1)]
code += [hlt()]

out = Path(__file__).resolve().parents[1] / "guest" / "jitstress.bin"
out.parent.mkdir(parents=True, exist_ok=True)
with out.open("wb") as f:
    for i in code:
        f.write(struct.pack("<I", i))
print("wrote", out, len(code) * 4)
