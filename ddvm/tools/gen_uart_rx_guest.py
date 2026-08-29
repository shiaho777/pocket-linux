#!/usr/bin/env python3
import struct
from pathlib import Path
import sys
sys.path.insert(0, str(Path(__file__).resolve().parent))
from asmutil import movz, movk, mov64, msr_key, mrs_key, str_w, ldr_w, b, hlt, wfi, isb


UART = 0x09000000
GICD = 0x08000000
GICC = 0x08010000
RX_IRQ = 33
VBAR_KEY = 0x30C00
IAR1_KEY = 0x30CC0
EOIR1_KEY = 0x30CC1

main = []
main += mov64(0, 0x80000000)
main += [msr_key(VBAR_KEY, 0)]
main += mov64(1, GICD)
main += mov64(0, 1)
main += [str_w(0, 1, 0)]
main += mov64(0, 1 << (RX_IRQ % 32))
main += [str_w(0, 1, (0x100 + (RX_IRQ // 32) * 4) // 4)]
main += mov64(1, GICC)
main += mov64(0, 3)
main += [str_w(0, 1, 0)]
main += [isb(), 0xD50342FF]
main += [wfi(), b(-2)]

handler = []
handler += mov64(1, UART)
handler += [ldr_w(0, 1)]
handler += [str_w(0, 1)]
handler += [mrs_key(IAR1_KEY, 0)]
handler += [msr_key(EOIR1_KEY, 0)]
handler += [hlt()]

words = main[:]
while len(words) * 4 < 0x280:
    words.append(0xD503201F)
words.extend(handler)

out = Path(__file__).resolve().parents[1] / "guest" / "uart_rx.bin"
with out.open("wb") as f:
    for i in words:
        f.write(struct.pack("<I", i))
print("wrote", out, len(words) * 4)
