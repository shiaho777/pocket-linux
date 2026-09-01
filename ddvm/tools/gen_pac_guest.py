#!/usr/bin/env python3
"""PAC regression guest: verifies the engine's auth=strip semantics.

Checks (one letter each), then " OK\n":
  P  XPACI strips the dirty top byte of a signed pointer
  O  AUTIA strips a signed pointer in place
  K  AUTIASP strips x30 in place
  S  PACIZA->AUTIZA round-trip keeps the pointer (reads Rd, not x31)
  D  load through a dirty-top-byte pointer returns intact data
  B  BRAA jumps through a dirty target; a self-branch poison right after it
     proves the jump really happened (landing is the OK tail)
Any check failure prints "F\n" and halts. Run with dd_host_run --interp
--expect 'POKSDB OK'.
"""
import struct
from pathlib import Path
from asmutil import *

UART = 0x09000000
SCRATCH = 0x81000000
DATA = 0x82000000
BASE = 0x80000000
PAC_BYTE = 0x5A

EQ, NE = 0, 1


def b_cond(off, cond):
    return 0x54000000 | ((off & 0x7FFFF) << 5) | cond


def xpaci(rd):
    return 0xDAC143E0 | rd


def autia(rd, rn):
    return 0xDAC10000 | (0b000100 << 10) | (rn << 5) | rd


def paciza(rd):
    return 0xDAC10000 | (0b001000 << 10) | (rd << 5) | rd


def autiza(rd):
    return 0xDAC10000 | (0b001100 << 10) | (rd << 5) | rd


def autiasp():
    return 0xD503239F


def braa(rn, rm_):
    return 0xD71F0000 | (rm_ << 16) | (rn << 5)


def cmp_x(rn, rm_):
    return 0xEB000000 | (rm_ << 16) | (rn << 5) | 31


def strb(rt, rn, imm=0):
    return 0x39000000 | ((imm & 0xFFF) << 10) | (rn << 5) | rt


def mov64_full(rd, val):
    return [
        movz(rd, val & 0xFFFF, 0),
        movk(rd, (val >> 16) & 0xFFFF, 1),
        movk(rd, (val >> 32) & 0xFFFF, 2),
        movk(rd, (val >> 48) & 0xFFFF, 3),
    ]


def checks():
    code = []
    fails = []

    def out(s):
        for ch in s:
            code.extend(mov64(0, ord(ch)))
            code.append(strb(0, 28, 0))

    def cmp_imm(reg, want):
        code.extend(mov64(9, want))
        code.append(cmp_x(reg, 9))
        fails.append(len(code))
        code.append(b_cond(0, NE))

    code.extend(mov64(28, UART))
    code.extend(mov64(27, SCRATCH))

    # P: XPACI
    code.extend(mov64(4, (PAC_BYTE << 56) | DATA))
    code.append(xpaci(4))
    cmp_imm(4, DATA)
    out("P")

    # O: AUTIA
    code.extend(mov64(4, (PAC_BYTE << 56) | DATA))
    code.append(autia(4, 4))
    cmp_imm(4, DATA)
    out("O")

    # K: AUTIASP
    code.extend(mov64(30, (PAC_BYTE << 56) | SCRATCH))
    code.append(autiasp())
    cmp_imm(30, SCRATCH)
    out("K")

    # S: PACIZA/AUTIZA round-trip
    code.extend(mov64(5, DATA))
    code.append(paciza(5))
    code.append(autiza(5))
    cmp_imm(5, DATA)
    out("S")

    # D: dirty-pointer load
    code.extend(mov64(6, 0xDEADBEEF))
    code.append(str_x(6, 27, 0))
    code.extend(mov64(7, (PAC_BYTE << 56) | SCRATCH))
    code.append(ldr_x(8, 7, 0))
    cmp_imm(8, 0xDEADBEEF)
    out("D")

    return code, fails


def main():
    # pass 1: measure the checks block length
    probe, fails = checks()
    L = len(probe)

    # layout: [checks: 0..L) [BRAA setup+braa: L..L+5) [poison: L+5) [FAIL) [OK)
    # BRAA target = OK block start (dirty top byte on it).
    # FAIL block = "F\n" out (2*2+? insns) + hlt; OK block = " OK\n" out + hlt.
    # sizes: out("F\n") = len("F\n")*(mov64<=4 + 1); hlt=1. Compute exactly:
    def out_len(s):
        return sum(len(mov64(0, ord(ch))) + 1 for ch in s)

    fail_len = out_len("F\n") + 1
    ok_len = out_len(" OK\n") + 1
    ok_pc = L + 5 + 1 + fail_len          # checks + braa block + poison + fail

    code, fails = checks()
    assert len(code) == L
    # BRAA: x11 = dirty(OK_PC); BRAA x11, x11
    code.extend(mov64_full(11, (PAC_BYTE << 56) | (BASE + 4 * ok_pc)))
    code.append(braa(11, 11))
    assert len(code) == L + 5
    # poison: B self
    code.append(0x17FFFFFF)
    # FAIL block
    fail_pc = len(code)
    for j in fails:
        code[j] = b_cond(fail_pc - j, NE)

    def out(s):
        for ch in s:
            code.extend(mov64(0, ord(ch)))
            code.append(strb(0, 28, 0))

    out("F\n")
    code.append(hlt())
    assert len(code) == ok_pc, (len(code), ok_pc)
    out(" OK\n")
    code.append(hlt())

    out_path = Path(__file__).resolve().parents[1] / "guest" / "pac.bin"
    out_path.write_bytes(b"".join(struct.pack("<I", w) for w in code))
    print("wrote", out_path, len(code) * 4)


if __name__ == "__main__":
    main()
