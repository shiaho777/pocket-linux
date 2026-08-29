#!/usr/bin/env python3
import struct
from pathlib import Path

root = Path(__file__).resolve().parents[1]
hello = (root / "guest" / "hello.bin").read_bytes()
# pad to 4k sector-aligned
disk = bytearray(hello)
while len(disk) % 512:
    disk.append(0)
# fill rest to 64KiB so virtio size is non-trivial
disk.extend(b"\0" * (65536 - len(disk)))
out = root / "guest" / "boot.img"
out.write_bytes(disk)
print("wrote", out, len(disk))
