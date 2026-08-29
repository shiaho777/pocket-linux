#!/usr/bin/env python3
import struct
from pathlib import Path
from asmutil import *

# Layout:
# 0x000 main EL1
# 0x400 sync-from-lower handler (SVC)
# 0x800 EL0 user code

main = []
# VBAR = 0x80000000
main += mov64(0, 0x80000000)
main += [msr_key(0x30C00, 0)]
# SP_EL0 = 0x8000F000
main += mov64(0, 0x8000F000)
main += [msr_key(0x30410, 0)]
# ELR = user
main += mov64(0, 0x80000800)
main += [msr_key(0x30401, 0)]
# SPSR = EL0t (M=0, SP=0)  -> 0x0
main += mov64(0, 0)
main += [msr_key(0x30400, 0)]
main += [isb(), eret()]
# should not return; if does hlt
main += [hlt()]

# pad to 0x400
while len(main) * 4 < 0x400:
    main.append(nop())

# SVC handler at 0x400: write 'U' then HLT (success path)
handler = []
handler += mov64(1, 0x09000000)
handler += mov64(0, ord('U'))
handler += [str_w(0, 1, 0)]
handler += mov64(0, ord('\n'))
handler += [str_w(0, 1, 0)]
handler += [hlt()]
main.extend(handler)

while len(main) * 4 < 0x800:
    main.append(nop())

# EL0 user: SVC #1
user = [svc(1), hlt()]
main.extend(user)

out = Path(__file__).resolve().parents[1] / "guest" / "el0.bin"
with out.open("wb") as f:
    for i in main:
        f.write(struct.pack("<I", i))
print("wrote", out, len(main) * 4)
