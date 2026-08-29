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

def uart_putc(w0_w1, rd):
    return [mov64(1, 0x09000000)] + [0xB9000020 | (rd << 5) | 1]

code = []
msg = b"DT\n"
for ch in msg:
    code += mov64(0, ch)
    code += mov64(1, 0x09000000)
    code.append(0xB9000020)
code.append(0xD4000001)

out = Path(__file__).resolve().parents[1] / "guest" / "dtok.bin"
out.parent.mkdir(parents=True, exist_ok=True)
with out.open("wb") as f:
    for i in code:
        f.write(struct.pack("<I", i))
print(f"wrote {out} ({len(code)*4} bytes)")
