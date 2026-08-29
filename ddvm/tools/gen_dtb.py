#!/usr/bin/env python3
import struct, sys
from pathlib import Path

FDT_BEGIN_NODE, FDT_END_NODE, FDT_PROP, FDT_END = 1, 2, 3, 9

def align4(b: bytes) -> bytes:
    return b + b'\x00' * ((4 - (len(b) % 4)) % 4)

class Fdt:
    def __init__(self):
        self.strings = bytearray()
        self.soff = {}
        self.struct = bytearray()

    def s(self, name: str) -> int:
        if name not in self.soff:
            self.soff[name] = len(self.strings)
            self.strings += name.encode() + b'\x00'
        return self.soff[name]

    def begin(self, name: str):
        self.struct += struct.pack('>I', FDT_BEGIN_NODE)
        self.struct += align4(name.encode() + b'\x00')

    def end(self):
        self.struct += struct.pack('>I', FDT_END_NODE)

    def prop(self, name: str, data: bytes):
        self.struct += struct.pack('>III', FDT_PROP, len(data), self.s(name))
        self.struct += align4(data)

    def prop_u32(self, name, *vals):
        self.prop(name, b''.join(struct.pack('>I', v & 0xffffffff) for v in vals))

    def prop_u64(self, name, *vals):
        self.prop(name, b''.join(struct.pack('>Q', v & 0xffffffffffffffff) for v in vals))

    def prop_str(self, name, s):
        self.prop(name, s.encode() + b'\x00')

    def prop_empty(self, name):
        self.prop(name, b'')

    def finish(self) -> bytes:
        self.struct += struct.pack('>I', FDT_END)
        strings = bytes(self.strings)
        st = bytes(self.struct)
        off_struct = 40
        off_strings = off_struct + len(st)
        totalsize = off_strings + len(strings)
        header = struct.pack(
            '>IIIIIIIIII',
            0xd00dfeed,
            totalsize,
            off_struct,
            off_strings,
            off_strings + len(strings),  # off_mem_rsvmap = end (empty reserved, store at end)
            17,  # version
            16,  # last_comp_version
            0,   # boot_cpuid_phys
            len(strings),
            len(st),
        )
        # put empty reserve map after strings
        # Actually off_mem_rsvmap must be valid: two zero u64s
        # Rebuild with reserve before struct
        rsv = struct.pack('>QQ', 0, 0)
        off_rsv = 40
        off_struct = off_rsv + len(rsv)
        off_strings = off_struct + len(st)
        totalsize = off_strings + len(strings)
        header = struct.pack(
            '>IIIIIIIIII',
            0xd00dfeed,
            totalsize,
            off_struct,
            off_strings,
            off_rsv,
            17,
            16,
            0,
            len(strings),
            len(st),
        )
        return header + rsv + st + strings


def build(ram_base=0x80000000, ram_size=256<<20, initrd_start=0, initrd_end=0,
          bootargs='console=ttyAMA0,115200 earlycon=pl011,0x09000000 keep_bootcon') -> bytes:
    f = Fdt()
    f.begin('')
    f.prop_u32('#address-cells', 2)
    f.prop_u32('#size-cells', 2)
    f.prop_str('compatible', 'linux,dummy-virt')
    f.prop_str('model', 'DarwinDroid')

    f.begin('chosen')
    f.prop_str('bootargs', bootargs)
    f.prop_str('stdout-path', '/pl011@9000000')
    if initrd_end > initrd_start:
        f.prop_u64('linux,initrd-start', initrd_start)
        f.prop_u64('linux,initrd-end', initrd_end)
    f.end()

    f.begin('memory@80000000')
    f.prop_str('device_type', 'memory')
    f.prop_u64('reg', ram_base, ram_size)
    f.end()

    f.begin('cpus')
    f.prop_u32('#address-cells', 1)
    f.prop_u32('#size-cells', 0)
    f.begin('cpu@0')
    f.prop_str('device_type', 'cpu')
    f.prop_str('compatible', 'arm,cortex-a57')
    f.prop_u32('reg', 0)
    f.prop_str('enable-method', 'psci')
    f.end()
    f.end()

    f.begin('psci')
    f.prop_str('compatible', 'arm,psci-0.2')
    f.prop_str('method', 'smc')
    f.end()

    f.begin('timer')
    f.prop_str('compatible', 'arm,armv8-timer')
    # PPI 13,14,11,10 — GIC format <1 irq flags>
    f.prop_u32('interrupts',
               1, 13, 0xf08,
               1, 14, 0xf08,
               1, 11, 0xf08,
               1, 10, 0xf08)
    f.prop_empty('always-on')
    f.end()

    f.begin('intc@8000000')
    f.prop_str('compatible', 'arm,gic-v3')
    f.prop_u32('#interrupt-cells', 3)
    f.prop_empty('interrupt-controller')
    f.prop_u64('reg',
               0x08000000, 0x10000,
               0x080A0000, 0x20000)
    f.prop_u32('#redistributor-regions', 1)
    f.prop_u64('redistributor-stride', 0x20000)
    f.end()

    f.begin('pl011@9000000')
    f.prop_str('compatible', 'arm,pl011\0arm,primecell')
    f.prop_u64('reg', 0x09000000, 0x1000)
    f.prop_u32('interrupts', 0, 1, 4)
    f.prop_str('clock-names', 'uartclk\0apb_pclk')
    f.prop_u32('clocks', 0, 0)  # phandles optional for earlycon by mmio
    f.end()

    f.begin('simplefb@10000000')
    f.prop_str('compatible', 'simple-framebuffer')
    f.prop_u64('reg', 0x10000000, 640*480*4)
    f.prop_u32('width', 640)
    f.prop_u32('height', 480)
    f.prop_u32('stride', 640*4)
    f.prop_str('format', 'a8r8g8b8')
    f.end()

    f.end()
    return f.finish()

if __name__ == '__main__':
    ram = int(sys.argv[1]) if len(sys.argv) > 1 else 256 << 20
    ist = int(sys.argv[2]) if len(sys.argv) > 2 else 0
    ien = int(sys.argv[3]) if len(sys.argv) > 3 else 0
    out = Path(sys.argv[4]) if len(sys.argv) > 4 else Path('guest/virt.dtb')
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_bytes(build(ram_size=ram, initrd_start=ist, initrd_end=ien))
    print(out, out.stat().st_size)
