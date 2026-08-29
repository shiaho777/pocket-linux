#!/usr/bin/env python3
import struct
from pathlib import Path
from asmutil import *

MAILBOX = 0x80002F00
SEC = 0x80001000
FLAG = 0x80002E00

main = []
main += mov64(1, 0x09000000)
main += mov64(0, ord('A'))
main += [str_w(0, 1, 0)]
main += mov64(2, MAILBOX + 8)
main += mov64(0, SEC)
main += [str_x(0, 2, 0)]
main += mov64(3, FLAG)
poll = len(main)
main += [ldr_w(0, 3, 0)]
# cbnz w0, done; b poll
c = len(main)
main += [0, 0]
done = len(main)
main[c] = cbnz(0, done - c)
main[c + 1] = b(poll - (c + 1))
main += mov64(0, ord('C'))
main += [str_w(0, 1, 0)]
main += mov64(0, ord('\n'))
main += [str_w(0, 1, 0)]
main += [hlt()]

while len(main) * 4 < 0x1000:
    main.append(nop())

sec = []
sec += mov64(1, 0x09000000)
sec += mov64(0, ord('B'))
sec += [str_w(0, 1, 0)]
sec += mov64(2, FLAG)
sec += mov64(0, 1)
sec += [str_w(0, 2, 0)]
sec += [wfi(), b(-2)]
main.extend(sec)

out = Path(__file__).resolve().parents[1] / "guest" / "smp.bin"
with out.open("wb") as f:
    for i in main:
        f.write(struct.pack("<I", i))
print("wrote", out, len(main) * 4)
