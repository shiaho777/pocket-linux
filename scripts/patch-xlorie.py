#!/usr/bin/env python3
"""Patch the stock libXlorie post-swap infinite fence wait.

The stock renderer waits forever on the fence it just created after
eglSwapBuffers, so the next frame cannot start until the panel has
finished scanning the previous one. A zero timeout returns at once.
The draw itself is still waited on before the swap.

Usage: python3 patch-xlorie.py <path/to/arm64 libXlorie.so>
Idempotent: an already-patched (or absent) wait is left unchanged.
"""
import sys
from pathlib import Path

if len(sys.argv) != 2:
    raise SystemExit("usage: patch-xlorie.py <libXlorie.so>")
p = Path(sys.argv[1])
if not p.is_file():
    sys.exit(0)
data = bytearray(p.read_bytes())
fence = bytes.fromhex("211f8652")
wait = bytes.fromhex("03008092")
zero = bytes.fromhex("e3031faa")
start = 0
patched = 0
while True:
    k = data.find(fence, start)
    if k < 0:
        break
    window = data[k:k + 40]
    rel = window.find(wait)
    if rel >= 0:
        data[k + rel:k + rel + 4] = zero
        patched += 1
    start = k + 4
if patched > 1:
    raise SystemExit(f"expected at most one post-swap wait to patch, found {patched}")
if patched == 0:
    print("post-swap infinite wait already absent; left unchanged")
else:
    p.write_bytes(data)
    print(f"patched post-swap wait in {p}")