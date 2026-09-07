#!/usr/bin/env python3
"""BR/RET regression guest: plain BR/RET must honor Rn (not force x30).

Covers the M8 real-XNU fault where "br x16" (d61f0200, jump-table
dispatch) was decoded as "br x30" and landed back in the caller with SP
still 0xF0 down, corrupting the stack window. Checks (one letter each):
  B  br x16 jumps forward (not x30)
  R  blr x16 calls subroutine and returns (LR set)
  T  ret x16 jumps via non-30 register
  A  braaz x16 with dirty top byte strips and lands
  Z  blraaz x16 with dirty top byte calls and returns
  O  retab with dirty x30 strips and lands
  K  retaa with dirty x30 strips and lands
Any failure prints "F" and halts. Run: dd_host_run --interp --expect 'BLRTAYZOK'.
"""
import struct
from pathlib import Path
from asmutil import mov64, hlt, br, ret

UART = 0x09000000
BASE = 0x80000000
PAC_BYTE = 0x5A


def mov64_full(rd, val):
    from asmutil import movz, movk
    return [
        movz(rd, val & 0xFFFF, 0),
        movk(rd, (val >> 16) & 0xFFFF, 1),
        movk(rd, (val >> 32) & 0xFFFF, 2),
        movk(rd, (val >> 48) & 0xFFFF, 3),
    ]


def strb(rt, rn, imm=0):
    return 0x39000000 | ((imm & 0xFFF) << 10) | (rn << 5) | rt


def b_to(target_idx, cur_idx):
    off = target_idx - cur_idx
    return 0x14000000 | (off & 0x03FFFFFF)


def braaz(rn):
    return 0xD61F0000 | 0x081F | (rn << 5)


def blraaz(rn):
    return 0xD63F0000 | 0x081F | (rn << 5)


def ret_reg(rn):
    return 0xD65F0000 | (rn << 5)


def blr(rn):
    return 0xD63F0000 | (rn << 5)


def retaa():
    return 0xD65F0BFF


def retab():
    return 0xD65F0FFF


def out_seq(code, s, uart_reg=28):
    for ch in s:
        code.extend(mov64(0, ord(ch)))
        code.append(strb(0, uart_reg, 0))


def main():
    # Two-pass: pass 1 with placeholder addresses to measure, then rebuild.
    # Layout (indices in 4-byte words):
    #   main tests -> b OK -> FAIL -> SUB_R -> SUB_Z
    # All absolute targets resolved in pass 2 from measured label positions.
    for pass_no in range(2):
        code = []
        patches = []  # (idx, target_label)
        labels = {}

        def emit_mov_target(reg, label, dirty=False):
            # 4-insn mov64_full with placeholder; patch in pass 2 via labels.
            # In pass 1 use dummy; record for pass 2 by label name.
            idx = len(code)
            code.extend([0] * 4)
            patches.append((idx, reg, label, dirty))
            return idx

        def out(s):
            out_seq(code, s)

        code.extend(mov64(28, UART))

        # B: br x16 -> L_B
        emit_mov_target(16, "L_B")
        code.append(br(16))
        patches.append(("b", len(code), "FAIL"))
        code.append(0)
        labels["L_B"] = len(code)
        out("B")

        # R: blr x16 -> SUB_R, then out R
        emit_mov_target(16, "SUB_R")
        code.append(blr(16))
        labels["L_R"] = len(code)
        out("R")

        # T: ret x16 -> L_T
        emit_mov_target(16, "L_T")
        code.append(ret_reg(16))
        patches.append(("b", len(code), "FAIL"))
        code.append(0)
        labels["L_T"] = len(code)
        out("T")

        # A: braaz x16 (dirty) -> L_A
        emit_mov_target(16, "L_A", dirty=True)
        code.append(braaz(16))
        patches.append(("b", len(code), "FAIL"))
        code.append(0)
        labels["L_A"] = len(code)
        out("A")

        # Z: blraaz x16 (dirty) -> SUB_Z, then out Z
        emit_mov_target(16, "SUB_Z", dirty=True)
        code.append(blraaz(16))
        labels["L_Z"] = len(code)
        out("Z")

        # O: retab with dirty x30 -> L_O
        emit_mov_target(30, "L_O", dirty=True)
        code.append(retab())
        patches.append(("b", len(code), "FAIL"))
        code.append(0)
        labels["L_O"] = len(code)
        out("O")

        # K: retaa with dirty x30 -> L_K
        emit_mov_target(30, "L_K", dirty=True)
        code.append(retaa())
        patches.append(("b", len(code), "FAIL"))
        code.append(0)
        labels["L_K"] = len(code)
        out("K")

        patches.append(("b", len(code), "OK"))
        code.append(0)  # b OK

        labels["FAIL"] = len(code)
        out("F\n")
        code.append(hlt())

        labels["OK"] = len(code)
        out(" OK\n")
        code.append(hlt())

        labels["SUB_R"] = len(code)
        out("L")
        code.append(ret())

        labels["SUB_Z"] = len(code)
        out("Y")
        code.append(ret())

        # resolve patches
        resolved = []
        for p in patches:
            if p[0] == "b":
                _, b_idx, b_tgt = p
                resolved.append((b_idx, b_to(labels[b_tgt], b_idx)))
            else:
                idx, reg, tgt, dirty = p
                addr = BASE + 4 * labels[tgt]
                if dirty:
                    addr |= PAC_BYTE << 56
                seq = mov64_full(reg, addr)
                for k, w in enumerate(seq):
                    resolved.append((idx + k, w))
        for idx, w in resolved:
            code[idx] = w

        if pass_no == 0:
            saved_labels = dict(labels)
            saved_len = len(code)
        else:
            assert labels == saved_labels, (labels, saved_labels)
            assert len(code) == saved_len

    out_path = Path(__file__).resolve().parents[1] / "guest" / "br.bin"
    out_path.write_bytes(b"".join(struct.pack("<I", w) for w in code))
    print("wrote", out_path, len(code) * 4)


if __name__ == "__main__":
    from asmutil import movz, movk
    main()
