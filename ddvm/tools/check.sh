#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
export PYTHONPATH="$ROOT/tools${PYTHONPATH:+:$PYTHONPATH}"

python3 "$ROOT/tools/gen_hello.py"
python3 "$ROOT/tools/gen_mmu_guest.py"
python3 "$ROOT/tools/gen_mmu_on.py"
python3 "$ROOT/tools/gen_mmu16k.py"
python3 "$ROOT/tools/gen_irq_guest.py"
python3 "$ROOT/tools/gen_aic_guest.py"
python3 "$ROOT/tools/gen_disk_boot.py"
python3 "$ROOT/tools/gen_el0_guest.py"
python3 "$ROOT/tools/gen_virtio_guest.py"
python3 "$ROOT/tools/gen_smp_guest.py"
python3 "$ROOT/tools/gen_fb_guest.py"
python3 "$ROOT/tools/gen_uart_rx_guest.py"
python3 "$ROOT/tools/gen_virtio_irq_guest.py"
python3 "$ROOT/tools/gen_pac_guest.py"
python3 "$ROOT/tools/gen_br_guest.py"
python3 "$ROOT/tools/gen_simd_test.py"
python3 "$ROOT/tools/gen_simd_extra_guest.py"
python3 "$ROOT/tools/gen_fp_guest.py"
python3 "$ROOT/tools/gen_atomic_guest.py"

python3 "$ROOT/tools/harness.py" --bin "$ROOT/guest/hello.bin" --expect 'Hello VM!'
python3 "$ROOT/tools/harness.py" --bin "$ROOT/guest/jitstress.bin" --expect 'MMU'

case "$(uname -m)" in
arm64|aarch64) TRAMP="$ROOT/src/main/cpp/trampoline.S" ;;
*) TRAMP="" ;;
esac

# Honor the toolchain CI pins (DD_CLANG is the C compiler); derive the
# matching C++ driver from it. Fall back to the default host compiler.
if [ -n "${DD_CLANG:-}" ]; then
  CXX="${DD_CLANG%clang}clang++"
  [ -x "$CXX" ] || CXX="c++"
else
  CXX="c++"
fi

# Some local toolchains don't resolve a default sysroot — pin the macOS SDK
# explicitly when xcrun can find one (no-op on CI runners).
SDK_FLAGS=()
if [ "$(uname)" = "Darwin" ] && command -v xcrun >/dev/null 2>&1; then
  SDK_PATH="$(xcrun --show-sdk-path 2>/dev/null || true)"
  [ -n "$SDK_PATH" ] && SDK_FLAGS=(-isysroot "$SDK_PATH")
fi

"$CXX" "${SDK_FLAGS[@]}" -std=c++20 -O2 -I "$ROOT/src/main/cpp" -I "$ROOT/src/main/cpp/darwin" \
  "$ROOT/src/main/cpp/mem.cpp" "$ROOT/src/main/cpp/mmu.cpp" "$ROOT/src/main/cpp/cpu.cpp" \
  "$ROOT/src/main/cpp/jit.cpp" $TRAMP "$ROOT/src/main/cpp/dev.cpp" \
  "$ROOT/src/main/cpp/vm.cpp" "$ROOT/src/main/cpp/fdt.cpp" \
  "$ROOT/src/main/cpp/darwin/booter.c" "$ROOT/src/main/cpp/darwin/lzvn_decode.c" \
  "$ROOT/tools/host_run.cpp" -o /tmp/dd_host_run

"$CXX" "${SDK_FLAGS[@]}" -std=c++20 -O2 -I "$ROOT/src/main/cpp" -I "$ROOT/src/main/cpp/darwin" \
  "$ROOT/src/main/cpp/mem.cpp" "$ROOT/src/main/cpp/mmu.cpp" "$ROOT/src/main/cpp/cpu.cpp" \
  "$ROOT/src/main/cpp/jit.cpp" $TRAMP "$ROOT/src/main/cpp/dev.cpp" \
  "$ROOT/src/main/cpp/vm.cpp" "$ROOT/src/main/cpp/fdt.cpp" \
  "$ROOT/src/main/cpp/darwin/booter.c" "$ROOT/src/main/cpp/darwin/lzvn_decode.c" \
  "$ROOT/tools/snap_test.cpp" -o /tmp/dd_snap_test

"$CXX" "${SDK_FLAGS[@]}" -std=c++20 -O2 -I "$ROOT/src/main/cpp" -I "$ROOT/src/main/cpp/darwin" \
  "$ROOT/src/main/cpp/mem.cpp" "$ROOT/src/main/cpp/jit.cpp" $TRAMP \
  "$ROOT/tools/jit_unsafe_test.cpp" -o /tmp/dd_jit_unsafe_test
/tmp/dd_jit_unsafe_test

"$CXX" "${SDK_FLAGS[@]}" -std=c++20 -O2 -I "$ROOT/src/main/cpp" -I "$ROOT/src/main/cpp/darwin" \
  "$ROOT/src/main/cpp/mem.cpp" "$ROOT/src/main/cpp/mmu.cpp" "$ROOT/src/main/cpp/cpu.cpp" \
  "$ROOT/src/main/cpp/jit.cpp" $TRAMP "$ROOT/src/main/cpp/dev.cpp" \
  "$ROOT/src/main/cpp/vm.cpp" "$ROOT/src/main/cpp/fdt.cpp" \
  "$ROOT/tools/booter_selftest.cpp" "$ROOT/src/main/cpp/darwin/booter.c" \
  "$ROOT/src/main/cpp/darwin/lzvn_decode.c" -o /tmp/dd_booter_test

"$CXX" "${SDK_FLAGS[@]}" -std=c++20 -O2 -I "$ROOT/src/main/cpp" \
  "$ROOT/tools/bdif_test.cpp" "$ROOT/src/main/cpp/mem.cpp" "$ROOT/src/main/cpp/dev.cpp" \
  -o /tmp/dd_bdif_test
/tmp/dd_bdif_test
/tmp/dd_booter_test

/tmp/dd_host_run "$ROOT/guest/pac.bin" --interp --expect $'POKSD OK'
/tmp/dd_host_run "$ROOT/guest/br.bin" --interp --expect $'BLRTAYZOK'
/tmp/dd_host_run "$ROOT/guest/simd.bin" --interp --expect $'5050514000-1\n2150/Px'
/tmp/dd_host_run "$ROOT/guest/simd_extra.bin" --interp --expect $'P\n'
/tmp/dd_host_run "$ROOT/guest/hello.bin" --interp
/tmp/dd_host_run "$ROOT/guest/jitstress.bin" --interp --expect 'MMU'
/tmp/dd_host_run "$ROOT/guest/mmu_on.bin" --interp --idmap --expect 'OK'
/tmp/dd_host_run "$ROOT/guest/mmu16k.bin" --interp --idmap16k --expect $'MMU1\n'
/tmp/dd_host_run "$ROOT/guest/irq.bin" --interp --expect $'I\n'
/tmp/dd_host_run "$ROOT/guest/aic.bin" --interp --expect $'A30'
/tmp/dd_host_run "$ROOT/guest/boot.img" --interp --disk "$ROOT/guest/boot.img" --boot-disk --expect 'Hello VM!'
/tmp/dd_host_run "$ROOT/guest/el0.bin" --interp --expect $'U\n'
/tmp/dd_host_run "$ROOT/guest/virtio.bin" --interp --disk "$ROOT/guest/virtio.img" --expect 'Hello VM!'
/tmp/dd_host_run "$ROOT/guest/virtio_irq.bin" --interp --disk "$ROOT/guest/virtio.img" --expect 'Hello VM!'
/tmp/dd_host_run "$ROOT/guest/smp.bin" --interp --smp 2 --expect $'ABC\n'
/tmp/dd_host_run "$ROOT/guest/fb.bin" --interp --expect $'F\n'
/tmp/dd_host_run "$ROOT/guest/uart_rx.bin" --interp --uart-in 'X' --inject-at 2000 --expect 'X'
/tmp/dd_host_run "$ROOT/guest/fp.bin" --interp --expect $'POK\n'
/tmp/dd_host_run "$ROOT/guest/fp.bin" --jit --expect $'POK\n'
/tmp/dd_host_run "$ROOT/guest/atomic.bin" --interp --expect 'ABCDEF0G0HIJKLM0N1O0P0Q00R0STUUUWYZ[\]\\`bcde240??6021021'
/tmp/dd_snap_test "$ROOT/guest/hello.bin" /tmp/dd_snap.bin

echo "ALL PASS"
