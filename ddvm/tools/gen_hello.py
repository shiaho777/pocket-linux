#!/usr/bin/env python3
import struct
from pathlib import Path

code = [
    0xD2800001,
    0xF2A12001,
    0xD2800900, 0xB9000020,
    0xD2800CA0, 0xB9000020,
    0xD2800D80, 0xB9000020,
    0xD2800D80, 0xB9000020,
    0xD2800DE0, 0xB9000020,
    0xD2800400, 0xB9000020,
    0xD2800AC0, 0xB9000020,
    0xD28009A0, 0xB9000020,
    0xD2800420, 0xB9000020,
    0xD2800140, 0xB9000020,
    0xD4000001,
    0xD4400000,
    0xD503207F,
    0x17FFFFFF,
]
out = Path(__file__).resolve().parents[1] / "guest" / "hello.bin"
out.parent.mkdir(parents=True, exist_ok=True)
with out.open("wb") as f:
    for i in code:
        f.write(struct.pack("<I", i))
print(f"wrote {out} ({len(code)*4} bytes)")
