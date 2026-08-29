#!/usr/bin/env python3
import struct
from pathlib import Path
from asmutil import *

VIRTIO = 0x0A000000
GICD = 0x08000000
GICC = 0x08010000
QBASE = 0x80004000
REQ = 0x80005000
DATA = REQ + 16
STATUS = DATA + 64
BLK_IRQ = 34
IAR1_KEY = 0x30CC0
EOIR1_KEY = 0x30CC1
UART = 0x09000000

def stw(rt, rn, off): return str_w(rt, rn, off >> 2)
def stx(rt, rn, off): return str_x(rt, rn, off >> 3)
def ldw(rt, rn, off): return ldr_w(rt, rn, off >> 2)

code = []
code += mov64(0, 0x80000000)
code += [msr_key(0x30C00, 0)]
code += mov64(1, GICD)
code += mov64(0, 1)
code += [stw(0, 1, 0)]
code += mov64(0, 1 << (BLK_IRQ % 32))
code += [stw(0, 1, 0x100 + (BLK_IRQ // 32) * 4)]
code += mov64(1, GICC)
code += mov64(0, 3)
code += [stw(0, 1, 0)]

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

code += [isb(), 0xD50342FF]

kick = len(code)
code += [stw(0, 9, 0x50)]
code += [wfi()]
code += [b(kick + 2 - (len(code)))]

main_len = len(code) * 4
if main_len < 0x280:
    code += [nop()] * ((0x280 - main_len) // 4)

handler = []
handler += mov64(1, VIRTIO)
handler += [ldw(0, 1, 0x60)]
handler += mov64(0, 1)
handler += [stw(0, 1, 0x64)]
handler += [mrs_key(IAR1_KEY, 0)]
handler += [msr_key(EOIR1_KEY, 0)]
handler += mov64(1, UART)
handler += mov64(2, DATA)
for i in range(9):
    handler += [ldrb(0, 2, i), stw(0, 1, 0)]
handler += [hlt()]
code += handler

root = Path(__file__).resolve().parents[1]
out = root / "guest" / "virtio_irq.bin"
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
