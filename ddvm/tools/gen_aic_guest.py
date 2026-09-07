#!/usr/bin/env python3
"""gen_aic_guest.py — AIC mask-gate + WFE wake regression guest.

The guest parks in `wfe; b .` after arming the physical timer through the
Apple AIC (not the GICv2 CPU interface). The timer IRQ (line 30) can only be
delivered if:
  - AIC MASK_CLR drives the shared core's enable state (XNU never writes
    GICD ISENABLER), and the GICD/GICC global enables are forced on since
    XNU never programs those either, and
  - WFE fast-forwards virtual time to the timer compare (a no-op WFE pins
    the park loop forever with interrupts masked in DAIF).

Handler reads AIC EVENT, expects IRQ 30, prints 'A','3','0', halts.
Pre-fix behaviour: park forever, no output, harness times out.
"""
import struct
from pathlib import Path
from asmutil import *


def bcond(cond, off):
    return 0x54000000 | ((off & 0x7FFFF) << 5) | cond

AIC = 0x090A0000
AIC_EVENT = AIC + 0x2004
AIC_MASK_SET = AIC + 0x4100
AIC_MASK_CLR = AIC + 0x4180
UART = 0x09000000
TIMER_IRQ = 30

main = []
# vbar = 0x80000000 (image base)
main += mov64(0, 0x80000000)
main += [msr_key(0x30C00, 0)]
# MASK_SET all 32 lines of word 0 — nothing may be delivered while masked
main += mov64(1, AIC_MASK_SET)
main += mov64(0, 0xFFFFFFFF)
main += [str_w(0, 1, 0)]
# MASK_CLR line 30 only
main += mov64(1, AIC_MASK_CLR)
main += mov64(0, 1 << TIMER_IRQ)
main += [str_w(0, 1, 0)]
# CNTP_CVAL = cntpct + 20000, CNTP_CTL = 1 (enable, unmasked)
main += [mrs_key(0x33E01, 0)]                # x0 = CNTPCT_EL0
main += mov64(1, 20000)
main += [0x8B010000]                          # add x0, x0, x1
main += [msr_key(0x33E22, 0)]                 # CNTP_CVAL_EL0 = x0
main += mov64(0, 1)
main += [msr_key(0x33E21, 0)]                 # CNTP_CTL_EL0 = 1
# unmask IRQs + open the CPU-interface group-1 enable (XNU drives ICC sysregs,
# never the GICv2 CPU interface), then park in wfe forever
main += [0xD50342FF]                          # msr daifclr, #2
main += mov64(0, 1)
main += [msr_key(0x30CC7, 0)]                 # ICC_IGRPEN1_EL1 = 1
park = len(main)
main += [0xD503205F]                          # wfe
main += [b(park - (park + 1))]                # b park

handler = []
handler += mov64(1, AIC_EVENT)
handler += [ldr_w(0, 1, 0)]                   # w0 = IACK
# uart 'A'
handler += mov64(2, UART)
handler += mov64(3, ord('A'))
handler += [str_w(3, 2, 0)]
# expect irq 30: print digit chars of the acked number ('3','0') or '?' on mismatch
handler += mov64(4, TIMER_IRQ)
handler += [0x6B04001F]                       # cmp w0, w4  (subs wzr, w0, w4)
bad = len(handler)
handler += [0]                                # b.ne bad, patched below
ok = len(handler)
handler += mov64(3, ord('3'))
handler += [str_w(3, 2, 0)]
handler += mov64(3, ord('0'))
handler += [str_w(3, 2, 0)]
handler += [hlt()]
badlbl = len(handler)
handler += mov64(3, ord('?'))
handler += [str_w(3, 2, 0)]
handler += [hlt()]
handler[bad] = bcond(1, badlbl - bad)         # cond 1 = NE

words = main[:]
while len(words) * 4 < 0x280:
    words.append(nop())
words.extend(handler)

out = Path(__file__).resolve().parents[1] / "guest" / "aic.bin"
with out.open("wb") as f:
    for i in words:
        f.write(struct.pack("<I", i))
print("wrote", out, len(words) * 4)
