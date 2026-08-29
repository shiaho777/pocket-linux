#!/usr/bin/env python3
import struct
from pathlib import Path
from asmutil import *

FB_CTRL = 0x09030000
FB_MEM = 0x10000000
UART = 0x09000000

def fill_loop(code, color, words):
    code += mov64(2, color)
    code += mov64(3, words)
    loop = len(code)
    code += [str_w(2, 1, 0)]
    code += [add_imm(1, 1, 4)]
    code += [sub_imm(3, 3, 1)]
    code.append(0)
    i = len(code) - 1
    code[i] = cbnz(3, loop - i)

code = []
code += mov64(1, FB_MEM)
fill_loop(code, 0xFF3366FF, 64 * 40)
fill_loop(code, 0xFF33FF66, 64 * 24)
code += mov64(5, FB_CTRL)
code += mov64(0, 1)
code += [str_w(0, 5, 0x10 // 4)]
code += mov64(6, UART)
code += mov64(0, ord("F"))
code += [str_w(0, 6, 0)]
code += mov64(0, ord("\n"))
code += [str_w(0, 6, 0)]
code += [hlt()]

out = Path(__file__).resolve().parents[1] / "guest" / "fb.bin"
out.write_bytes(b"".join(struct.pack("<I", w) for w in code))
print("wrote", out, len(code) * 4)
