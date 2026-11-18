#!/usr/bin/env bash
#
# Cross-compile virglrenderer's virgl_test_server for Android arm64 and place
# it at app/src/main/jniLibs/arm64-v8a/libvirgl-server.so.
#
# This is the GPU-acceleration backend: the guest's Mesa virgl driver connects
# to this server over a unix socket and renders on the phone's real GPU.
#
# Requirements:
#   - Android NDK r26 (26.1.10909125) with ANDROID_NDK_HOME or NDK dir arg
#   - meson >= 1.0, ninja, pkg-config, python3 (with PyYAML), git
#   - macOS or Linux host
#
# The build applies scripts/virgl/virgl-android.patch (embedded-server
# lifecycle, surfaceless EGL/GLES winsys, Android header shims) on top of a
# pinned virglrenderer commit, and statically links a pinned libepoxy.
#
set -euo pipefail

VIRGL_COMMIT="01637fc76f59a6a4ccb622de0a1d7530c7073917"
EPOXY_COMMIT="d1f952c4565c389d82fd1657153e84e050f35b27"
API_LEVEL=24
ABI="arm64-v8a"
TRIPLE="aarch64-linux-android"

REPO_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
WORK="${VIRGL_BUILD_DIR:-$(mktemp -d /tmp/virgl-android-build.XXXXXX)}"
NDK="${ANDROID_NDK_HOME:-${1:-}}"
if [ -z "$NDK" ]; then
  for cand in "$HOME/Library/Android/sdk/ndk/26.1.10909125" \
              "$HOME/Android/Sdk/ndk/26.1.10909125"; do
    [ -d "$cand" ] && NDK="$cand" && break
  done
fi
if [ -z "$NDK" ] || [ ! -d "$NDK" ]; then
  echo "ERROR: Android NDK not found. Set ANDROID_NDK_HOME or pass the NDK path." >&2
  exit 1
fi

# Host toolchain dir name differs by OS.
case "$(uname -s)" in
  Darwin) HOST_TAG="darwin-x86_64" ;;
  Linux)  HOST_TAG="linux-x86_64" ;;
  *) echo "Unsupported host OS" >&2; exit 1 ;;
esac
TOOLCHAIN="$NDK/toolchains/llvm/prebuilt/$HOST_TAG"
SYSROOT="$TOOLCHAIN/sysroot"
CC="$TOOLCHAIN/bin/${TRIPLE}${API_LEVEL}-clang"
CXX="$TOOLCHAIN/bin/${TRIPLE}${API_LEVEL}-clang++"
AR="$TOOLCHAIN/bin/llvm-ar"
STRIP="$TOOLCHAIN/bin/llvm-strip"
LIBDIR="$SYSROOT/usr/lib/${TRIPLE}/${API_LEVEL}"

echo "==> Work dir: $WORK"
echo "==> NDK:      $NDK"
mkdir -p "$WORK"

# --- pkg-config shims for NDK EGL/GLES (no .pc files ship with the NDK) ---
PCDIR="$WORK/pkgconfig"
mkdir -p "$PCDIR"
for spec in "egl:1.5:-lEGL" "glesv2:3.2:-lGLESv2" "glesv1_cm:1.0:-lGLESv1_CM"; do
  name="${spec%%:*}"; rest="${spec#*:}"; ver="${rest%%:*}"; libs="${rest#*:}"
  cat > "$PCDIR/$name.pc" <<EOF
prefix=$SYSROOT/usr
includedir=\${prefix}/include
libdir=$LIBDIR
Name: $name
Description: Android $name (NDK shim)
Version: $ver
Cflags: -I\${includedir}
Libs: $libs
EOF
done

# --- Android header shims (mesa includes AOSP-only log/cutils headers) ---
SHIM="$WORK/shim"
mkdir -p "$SHIM/log" "$SHIM/cutils"
cp "$REPO_ROOT/scripts/virgl/shim/log/log.h" "$SHIM/log/log.h"
cp "$REPO_ROOT/scripts/virgl/shim/cutils/properties.h" "$SHIM/cutils/properties.h"

# --- cross file ---
CROSS="$WORK/android-cross.txt"
cat > "$CROSS" <<EOF
[binaries]
c = '$CC'
cpp = '$CXX'
ar = '$AR'
strip = '$STRIP'
pkg-config = 'pkg-config'

[built-in options]
c_args = ['-I$SHIM', '-Wno-gnu-offsetof-extensions']
cpp_args = ['-I$SHIM']
c_link_args = ['-L$LIBDIR', '-llog']
cpp_link_args = ['-L$LIBDIR', '-llog']

[host_machine]
system = 'android'
cpu_family = 'aarch64'
cpu = 'aarch64'
endian = 'little'

[properties]
pkg_config_libdir = '$WORK/epoxy-install/usr/local/lib/pkgconfig:$PCDIR'
needs_exe_wrapper = true
EOF

export PKG_CONFIG_PATH="$PCDIR"
export PKG_CONFIG_LIBDIR="$PCDIR"

# --- libepoxy (static) ---
if [ ! -d "$WORK/epoxy-src" ]; then
  git clone https://github.com/anholt/libepoxy.git "$WORK/epoxy-src"
fi
git -C "$WORK/epoxy-src" checkout -q "$EPOXY_COMMIT"
meson setup "$WORK/epoxy-build" "$WORK/epoxy-src" --cross-file "$CROSS" \
  -Degl=yes -Dglx=no -Dx11=false -Dtests=false -Ddefault_library=static \
  --prefix=/usr/local >/dev/null
ninja -C "$WORK/epoxy-build" >/dev/null
DESTDIR="$WORK/epoxy-install" meson install -C "$WORK/epoxy-build" >/dev/null
# Fix the .pc prefix so virgl's cross build resolves headers/libs.
sed -i.bak "s|^prefix=.*|prefix=$WORK/epoxy-install/usr/local|" \
  "$WORK/epoxy-install/usr/local/lib/pkgconfig/epoxy.pc"
export PKG_CONFIG_PATH="$WORK/epoxy-install/usr/local/lib/pkgconfig:$PCDIR"
export PKG_CONFIG_LIBDIR="$PKG_CONFIG_PATH"

# --- virglrenderer (patched) ---
if [ ! -d "$WORK/virgl-src" ]; then
  git clone https://gitlab.freedesktop.org/virgl/virglrenderer.git "$WORK/virgl-src"
fi
git -C "$WORK/virgl-src" checkout -q "$VIRGL_COMMIT"
git -C "$WORK/virgl-src" apply "$REPO_ROOT/scripts/virgl/virgl-android.patch" || \
  echo "==> patch already applied or context drifted; continuing"
meson setup "$WORK/virgl-build" "$WORK/virgl-src" --cross-file "$CROSS" \
  -Dplatforms=egl -Dvrend=true -Dvenus=false -Dvideo=false -Dtests=false \
  '-Ddrm-renderers=[]' -Ddefault_library=static -Dtracing=none \
  "-Dc_link_args=-L$LIBDIR -llog" >/dev/null
ninja -C "$WORK/virgl-build" vtest/virgl_test_server

# --- install into the app ---
OUT="$REPO_ROOT/app/src/main/jniLibs/$ABI"
mkdir -p "$OUT"
cp "$WORK/virgl-build/vtest/virgl_test_server" "$OUT/libvirgl-server.so"
"$STRIP" "$OUT/libvirgl-server.so"
echo "==> Installed: $OUT/libvirgl-server.so ($(du -h "$OUT/libvirgl-server.so" | cut -f1))"