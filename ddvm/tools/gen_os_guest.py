#!/usr/bin/env python3
import struct
from pathlib import Path
from asmutil import *

FB_CTRL = 0x09030000
FB_MEM = 0x10000000
UART = 0x09000000
INPUT = 0x09040000
W, H = 400, 240

def mov_w(rd, imm):
    return mov64(rd, imm & 0xFFFFFFFF)

def str_w0(rt, rn, off=0):
    return [str_w(rt, rn, off // 4)]

def emit_fill(code, color_reg, tmp, nwords):
    code += mov64(tmp, nwords)
    loop = len(code)
    code += str_w0(color_reg, 1, 0)
    code += [add_imm(1, 1, 4)]
    code += [sub_imm(tmp, tmp, 1)]
    code.append(0)
    i = len(code) - 1
    code[i] = cbnz(tmp, loop - i)

def emit_rect(code, x, y, w, h, color):
    # clobbers x1,x2,x3,x4,x5,x9,x10
    code += mov64(9, color)
    code += mov64(2, y)
    code += mov64(10, h)
    yloop = len(code)
    # row ptr = FB_MEM + (y*W+x)*4
    code += mov64(3, W)
    # x4 = y * W using repeated add
    code += mov64(4, 0)
    code += mov64(5, 0)  # counter
    # simpler: since W=400, use madd if available - avoid. use shift approx? 
    # do mul via loop small: for i in y: acc+=W — too slow
    # hardcode W=400 = 256+128+16
    code += mov64(4, 0)
    # x2 is y; compute y*400 = y<<8 + y<<7 + y<<4
    code += [0xD37D0C45]  # lsl x5, x2, #8   if supported ubfm
    # use add loops for small y only — instead pass absolute pixel offset

code = []
# sp
code += mov64(0, 0x81000000)
code += [0x9100001F]  # mov sp, x0  is add sp,x0,#0 -> actually `mov sp, x0` = 0x9100001f? 
# mov sp, x0 encoding: 0x9100001F is add xzr? 
# Correct: mov sp, x0 = add sp, x0, #0 = 0x9100001F yes for SP

# print boot
code += mov64(3, UART)
for ch in b"DarwinDroid OS boot\n":
    code += mov64(0, ch)
    code += str_w0(0, 3, 0)

# x20 = frame counter
code += mov64(20, 0)

# main loop label
main = len(code)

# --- fill background ---
code += mov64(1, FB_MEM)
code += mov64(2, 0xFF121A24)
emit_fill(code, 2, 3, W * H)

# --- top bar ---
code += mov64(1, FB_MEM)
code += mov64(2, 0xFF0E1218)
emit_fill(code, 2, 3, W * 28)

# --- green title bar strip as brand (no font for speed) ---
# draw dock as 4 colored rects at bottom using row fills
# bottom dock y = H-48
dock_y = H - 48
# fill dock background row band
code += mov64(1, FB_MEM + dock_y * W * 4)
code += mov64(2, 0xCC1A2230)
emit_fill(code, 2, 3, W * 40)

# four icons: solid blocks
def fill_block(code, x, y, bw, bh, color):
    for row in range(bh):
        code += mov64(1, FB_MEM + ((y + row) * W + x) * 4)
        code += mov64(2, color)
        emit_fill(code, 2, 3, bw)

# icons
ix = (W - 200) // 2
iy = dock_y + 6
fill_block(code, ix + 10, iy, 36, 28, 0xFF3DDC84)
fill_block(code, ix + 58, iy, 36, 28, 0xFF5B8CFF)
fill_block(code, ix + 106, iy, 36, 28, 0xFFFFB020)
fill_block(code, ix + 154, iy, 36, 28, 0xFFFF6B8A)

# window chrome
wx, wy, ww, wh = 40, 50, 240, 120
# window body
for row in range(wh):
    code += mov64(1, FB_MEM + ((wy + row) * W + wx) * 4)
    code += mov64(2, 0xFF0C1018)
    emit_fill(code, 2, 3, ww)
# title
for row in range(28):
    code += mov64(1, FB_MEM + ((wy + row) * W + wx) * 4)
    code += mov64(2, 0xFF1A2230)
    emit_fill(code, 2, 3, ww)
# close btn
for row in range(14):
    code += mov64(1, FB_MEM + ((wy + 7 + row) * W + wx + ww - 22) * 4)
    code += mov64(2, 0xFFE25555)
    emit_fill(code, 2, 3, 14)

# accent line under title in window content
for row in range(8):
    code += mov64(1, FB_MEM + ((wy + 40 + row) * W + wx + 12) * 4)
    code += mov64(2, 0xFF3DDC84)
    emit_fill(code, 2, 3, ww - 24)

# present
code += mov64(4, FB_CTRL)
code += mov64(0, 1)
code += str_w0(0, 4, 0x10)

# poll input lightly and change window color on touch
code += mov64(5, INPUT)
code += [ldr_w(6, 5, 0x10 // 4)]  # seq
# if buttons pressed, draw cursor pixel
code += [ldr_w(7, 5, 0xC // 4)]  # buttons
code += [ldr_w(8, 5, 4 // 4)]  # x
code += [ldr_w(9, 5, 8 // 4)]  # y
# cursor: fb[(y*W+x)] = white if in range - skip complex, always draw at (x,y) clamped simply
# use only low bits
code += mov64(10, W)
# addr = FB + (y*W+x)*4 — approximate y*400 with shifts: y*256 + y*128 + y*16
code += mov64(11, 0)
# x11 = y << 8
code += [
    # lsl x11, x9, #8  via ubfm/sbfm: 0xD37D0D2B? 
    # use add loop  - y is small 0-239, mul by 400 via:
]
# simple: write white at FB_MEM + (x + y)*4 as crude cursor fallback? better skip cursor

# loop back - infinite
code.append(0)
i = len(code) - 1
code[i] = b(main - i)

# fix mov sp - use proper encoding
# replace first instructions
# Actually rebuild carefully with correct sp setup

out = Path(__file__).resolve().parents[1] / "guest" / "os.bin"
# Rebuild from scratch more carefully
code = []
code += mov64(0, 0x81000000)
code += [0x9100001F]  # mov sp,x0

code += mov64(3, UART)
for ch in b"DarwinDroid OS boot\n":
    code += mov64(0, ch)
    code += str_w0(0, 3, 0)

main = len(code)
code += mov64(1, FB_MEM)
code += mov64(2, 0xFF121A24)
emit_fill(code, 2, 3, W * H)

code += mov64(1, FB_MEM)
code += mov64(2, 0xFF0E1218)
emit_fill(code, 2, 3, W * 28)

dock_y = H - 48
code += mov64(1, FB_MEM + dock_y * W * 4)
code += mov64(2, 0xFF1A2230)
emit_fill(code, 2, 3, W * 40)

def block(x, y, bw, bh, color):
    global code
    for row in range(0, bh, 2):  # step 2 for speed
        code += mov64(1, FB_MEM + ((y + row) * W + x) * 4)
        code += mov64(2, color)
        emit_fill(code, 2, 3, bw)
        code += mov64(1, FB_MEM + ((y + row + 1) * W + x) * 4)
        code += mov64(2, color)
        emit_fill(code, 2, 3, bw)

ix = (W - 200) // 2
iy = dock_y + 8
block(ix + 10, iy, 36, 28, 0xFF3DDC84)
block(ix + 58, iy, 36, 28, 0xFF5B8CFF)
block(ix + 106, iy, 36, 28, 0xFFFFB020)
block(ix + 154, iy, 36, 28, 0xFFFF6B8A)

wx, wy, ww, wh = 40, 50, 260, 120
for row in range(0, wh, 2):
    code += mov64(1, FB_MEM + ((wy + row) * W + wx) * 4)
    code += mov64(2, 0xFF0C1018)
    emit_fill(code, 2, 3, ww)
    code += mov64(1, FB_MEM + ((wy + row + 1) * W + wx) * 4)
    code += mov64(2, 0xFF0C1018)
    emit_fill(code, 2, 3, ww)
for row in range(28):
    code += mov64(1, FB_MEM + ((wy + row) * W + wx) * 4)
    code += mov64(2, 0xFF1A2230)
    emit_fill(code, 2, 3, ww)
for row in range(14):
    code += mov64(1, FB_MEM + ((wy + 7 + row) * W + wx + ww - 22) * 4)
    code += mov64(2, 0xFFE25555)
    emit_fill(code, 2, 3, 14)
for row in range(10):
    code += mov64(1, FB_MEM + ((wy + 48 + row) * W + wx + 16) * 4)
    code += mov64(2, 0xFF3DDC84)
    emit_fill(code, 2, 3, ww - 32)

code += mov64(4, FB_CTRL)
code += mov64(0, 1)
code += str_w0(0, 4, 0x10)

code.append(0)
i = len(code) - 1
code[i] = b(main - i)

out.write_bytes(b"".join(struct.pack("<I", w) for w in code))
print("wrote", out, "bytes", len(code) * 4, "insns", len(code))
