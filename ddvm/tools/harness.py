#!/usr/bin/env python3
from __future__ import annotations
import argparse, struct
from pathlib import Path

RAM_BASE = 0x80000000
UART_BASE = 0x09000000
PAGE = 4096

class Mem:
    def __init__(self, size=16 << 20):
        self.ram = bytearray(size)
        self.uart = bytearray()
    def host_off(self, gpa):
        if RAM_BASE <= gpa < RAM_BASE + len(self.ram):
            return gpa - RAM_BASE
        return None
    def read(self, gpa, n):
        if gpa >= UART_BASE and gpa < UART_BASE + 0x1000:
            if gpa - UART_BASE == 0x18:
                return (0x90).to_bytes(n, "little")
            return bytes(n)
        off = self.host_off(gpa)
        if off is None:
            return bytes(n)
        return bytes(self.ram[off:off + n])
    def write(self, gpa, data: bytes):
        if gpa >= UART_BASE and gpa < UART_BASE + 0x1000:
            if gpa - UART_BASE == 0:
                self.uart.append(data[0])
            return True
        off = self.host_off(gpa)
        if off is None:
            return False
        self.ram[off:off + len(data)] = data
        return True

class Cpu:
    def __init__(self, mem: Mem):
        self.m = mem
        self.x = [0] * 31
        self.pc = RAM_BASE
        self.n = self.z = self.c = self.v = 0
        self.insns = 0
    def xr(self, i): return 0 if i == 31 else self.x[i]
    def xw(self, i, v):
        if i != 31: self.x[i] = v & ((1 << 64) - 1)
    def step(self):
        raw = self.m.read(self.pc, 4)
        insn = struct.unpack("<I", raw)[0]
        pc = self.pc
        def adv():
            self.pc = pc + 4
            self.insns += 1
        if (insn & 0xFFE0001F) == 0xD4000001:
            adv(); return "svc"
        if (insn & 0xFFE0001F) == 0xD4400000:
            adv(); return "hlt"
        if insn == 0xD503207F:
            adv(); return None
        if (insn & 0x7F800000) in (0x52800000, 0x72800000, 0x12800000, 0x32800000):
            sf = insn >> 31
            opc = (insn >> 29) & 3
            hw = (insn >> 21) & 3
            imm = (insn >> 5) & 0xFFFF
            rd = insn & 0x1F
            shift = hw * 16
            val = imm << shift
            cur = self.xr(rd)
            if not sf: cur &= 0xFFFFFFFF
            if opc == 0: cur = (~val) & (0xFFFFFFFFFFFFFFFF if sf else 0xFFFFFFFF)
            elif opc == 2: cur = val
            elif opc == 3: cur = (cur & ~(0xFFFF << shift)) | val
            elif opc == 1: cur |= val
            if not sf: cur &= 0xFFFFFFFF
            self.xw(rd, cur); adv(); return None
        if (insn & 0xFFC00000) in (0xB9000000, 0xF9000000, 0x39000000):
            size = 2 if (insn & 0xFFC00000) == 0xB9000000 else (3 if (insn & 0xFFC00000) == 0xF9000000 else 0)
            imm12 = (insn >> 10) & 0xFFF
            rn = (insn >> 5) & 0x1F
            rt = insn & 0x1F
            addr = self.xr(rn) + (imm12 << size)
            v = self.xr(rt)
            self.m.write(addr, v.to_bytes(1 << size, "little", signed=False)[: 1 << size])
            adv(); return None
        if (insn & 0xFFC00000) in (0xB9400000, 0xF9400000, 0x39400000):
            size = 2 if (insn & 0xFFC00000) == 0xB9400000 else (3 if (insn & 0xFFC00000) == 0xF9400000 else 0)
            imm12 = (insn >> 10) & 0xFFF
            rn = (insn >> 5) & 0x1F
            rt = insn & 0x1F
            addr = self.xr(rn) + (imm12 << size)
            raw = self.m.read(addr, 1 << size)
            self.xw(rt, int.from_bytes(raw, "little")); adv(); return None
        if (insn & 0x1F000000) == 0x11000000:
            sf = insn >> 31
            op = (insn >> 30) & 1
            sh = (insn >> 22) & 1
            imm = (insn >> 10) & 0xFFF
            if sh: imm <<= 12
            rn = (insn >> 5) & 0x1F
            rd = insn & 0x1F
            a = self.xr(rn)
            res = (a - imm) if op else (a + imm)
            if not sf: res &= 0xFFFFFFFF
            self.xw(rd, res); adv(); return None
        if (insn & 0x7C000000) == 0x14000000:
            imm26 = insn & 0x03FFFFFF
            if imm26 & 0x02000000: imm26 |= ~0x03FFFFFF
            link = (insn >> 31) & 1
            if link: self.xw(30, pc + 4)
            self.pc = (pc + (imm26 << 2)) & ((1 << 64) - 1)
            self.insns += 1
            return None
        return f"inval:{insn:08x}"

    def run(self, limit=100000):
        for _ in range(limit):
            r = self.step()
            if r in ("hlt", "svc"):
                if r == "svc":
                    continue
                return r
            if r and r.startswith("inval"):
                return r
        return "timeout"

def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--bin", type=Path, required=True)
    ap.add_argument("--expect", default="Hello VM!\n")
    args = ap.parse_args()
    data = args.bin.read_bytes()
    mem = Mem()
    mem.write(RAM_BASE, data)
    cpu = Cpu(mem)
    r = cpu.run()
    out = bytes(mem.uart).decode("latin1")
    print(f"exit={r} insns={cpu.insns} uart={out!r}")
    if args.expect not in out:
        raise SystemExit(f"expected {args.expect!r}")
    print("PASS")

if __name__ == "__main__":
    main()
