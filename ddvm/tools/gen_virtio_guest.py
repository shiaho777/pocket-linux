#!/usr/bin/env python3
import struct
from pathlib import Path
from asmutil import *

VIRTIO = 0x0A000000
QBASE = 0x80004000
REQ = 0x80005000
DATA = REQ + 16
STATUS = DATA + 64

def stw(rt, rn, off):
    return str_w(rt, rn, off // 4)

def stx(rt, rn, off):
    return str_x(rt, rn, off // 8)

def ldw(rt, rn, off):
    return ldr_w(rt, rn, off // 4)

code = []
code += mov64(9, VIRTIO)
code += mov64(0, 3)
code += [stw(0, 9, 0x70)]
code += mov64(0, 0)
code += [stw(0, 9, 0x30)]
code += mov64(0, 8)
code += [stw(0, 9, 0x38)]
code += mov64(0, QBASE)
code += [stw(0, 9, 0x80)]
code += mov64(0, 0)
code += [stw(0, 9, 0x84)]
code += mov64(0, QBASE + 0x100)
code += [stw(0, 9, 0x90)]
code += mov64(0, 0)
code += [stw(0, 9, 0x94)]
code += mov64(0, QBASE + 0x200)
code += [stw(0, 9, 0xA0)]
code += mov64(0, 0)
code += [stw(0, 9, 0xA4)]
code += mov64(0, 1)
code += [stw(0, 9, 0x44)]
code += mov64(0, 0xF)
code += [stw(0, 9, 0x70)]

code += mov64(10, QBASE)
code += mov64(0, REQ)
code += [stx(0, 10, 0)]
code += mov64(0, 16)
code += [stw(0, 10, 8)]
code += mov64(0, 0x00010001)
code += [stw(0, 10, 12)]
code += mov64(0, DATA)
code += [stx(0, 10, 16)]
code += mov64(0, 64)
code += [stw(0, 10, 24)]
code += mov64(0, 0x00020003)
code += [stw(0, 10, 28)]
code += mov64(0, STATUS)
code += [stx(0, 10, 32)]
code += mov64(0, 1)
code += [stw(0, 10, 40)]
code += mov64(0, 0x00000002)
code += [stw(0, 10, 44)]

code += mov64(11, REQ)
code += mov64(0, 0)
code += [stw(0, 11, 0)]
code += [stx(0, 11, 8)]

code += mov64(12, QBASE + 0x100)
code += mov64(0, 0x00010000)
code += [stw(0, 12, 0)]
code += mov64(0, 0)
code += [stw(0, 12, 4)]

code += mov64(13, QBASE + 0x200)
code += mov64(0, 0)
code += [stw(0, 13, 0)]

code += mov64(0, 0)
code += [stw(0, 9, 0x50)]

poll = len(code)
code += [ldw(0, 13, 0)]
fwd = len(code)
code.append(0)
code.append(0)
done = len(code)
code[fwd] = cbnz(0, done - fwd)
code[fwd + 1] = b(poll - (fwd + 1))

code += mov64(1, 0x09000000)
code += mov64(2, DATA)
for i in range(9):
    code += [ldrb(0, 2, i), str_w(0, 1, 0)]
code += [hlt()]

root = Path(__file__).resolve().parents[1]
out = root / "guest" / "virtio.bin"
with out.open("wb") as f:
    for i in code:
        f.write(struct.pack("<I", i))
print("wrote", out, len(code) * 4)

img = root / "guest" / "virtio.img"
payload = b"Hello VM!"
disk = bytearray(payload)
while len(disk) % 512:
    disk.append(0)
disk.extend(b"\0" * (4096 - len(disk)))
img.write_bytes(disk)
print("wrote", img, len(disk))
