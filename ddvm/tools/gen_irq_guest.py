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

def b(offset_insns):
    return 0x14000000 | (offset_insns & 0x03FFFFFF)

def hlt():
    return 0xD4400000

def wfi():
    return 0xD503207F

main = []
main += mov64(0, 0x80000000)
main += [msr_from_key(0x30C00, 0)]
main += mov64(1, 0x08000000)
main += mov64(0, 1)
main += [str_w(0, 1, 0)]
main += mov64(0, (1 << 30) | (1 << 29))
main += [str_w(0, 1, 0x100 // 4)]
main += mov64(1, 0x08010000)
main += mov64(0, 3)
main += [str_w(0, 1, 0)]
main += mov64(0, 5000)
main += [msr_from_key(0x33E22, 0)]
main += mov64(0, 1)
main += [msr_from_key(0x33E21, 0)]
main += [0xD50343DF]
main += [0xD50342FF]
main += [wfi(), b(-2)]

handler = []
handler += mov64(1, 0x09000000)
handler += mov64(0, ord('I'))
handler += [str_w(0, 1, 0)]
handler += mov64(0, ord('\n'))
handler += [str_w(0, 1, 0)]
handler += [hlt()]

words = main[:]
while len(words) * 4 < 0x280:
    words.append(0xD503201F)
words.extend(handler)

out = Path(__file__).resolve().parents[1] / "guest" / "irq.bin"
with out.open("wb") as f:
    for i in words:
        f.write(struct.pack("<I", i))
print("wrote", out, len(words) * 4)
