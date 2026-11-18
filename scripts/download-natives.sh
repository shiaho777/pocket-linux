#!/usr/bin/env bash










set -euo pipefail

REPO_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

echo "📦 Downloading termux-x11 nightly APK..."


APK_URL=$(curl -s \
  -H "Accept: application/vnd.github+json" \
  "https://api.github.com/repos/termux/termux-x11/releases/latest" \
  | python3 -c "
import sys, json
data = json.load(sys.stdin)
assets = data.get('assets', [])

for a in assets:
    name = a['name'].lower()
    if 'universal' in name and name.endswith('.apk'):
        print(a['browser_download_url'])
        break
" 2>/dev/null || echo "")

if [ -z "$APK_URL" ]; then

  APK_URL=$(curl -s \
    -H "Accept: application/vnd.github+json" \
    "https://api.github.com/repos/termux/termux-x11/releases/tags/nightly" \
    | python3 -c "
import sys, json
data = json.load(sys.stdin)
assets = data.get('assets', [])
for a in assets:
    name = a['name'].lower()
    if 'universal' in name and name.endswith('.apk'):
        print(a['browser_download_url'])
        break
" 2>/dev/null || echo "")
fi

if [ -z "$APK_URL" ]; then
  echo "❌ Could not find termux-x11 universal APK in releases."
  echo "   Check: https://github.com/termux/termux-x11/releases"
  exit 1
fi

echo "   → $APK_URL"
curl -fsSL -L -o "$TMP/termux-x11.apk" "$APK_URL"
echo "   Downloaded: $(du -sh "$TMP/termux-x11.apk" | cut -f1)"

echo ""
echo "📂 Extracting libXlorie.so for each ABI..."
unzip -q "$TMP/termux-x11.apk" -d "$TMP/apk"

X11_JNILIBS="$REPO_ROOT/x11-server/src/main/jniLibs"
for abi in arm64-v8a armeabi-v7a x86_64; do
  src="$TMP/apk/lib/$abi/libXlorie.so"
  dst="$X11_JNILIBS/$abi"
  if [ -f "$src" ]; then
    mkdir -p "$dst"
    cp "$src" "$dst/libXlorie.so"
    size=$(du -sh "$src" | cut -f1)
    echo "   ✓ $abi ($size)"
  else
    echo "   ⚠ $abi: libXlorie.so not found in APK"
  fi
done

# Patch the post-swap infinite fence wait (shared with CI workflows).
python3 "$REPO_ROOT/scripts/patch-xlorie.py" "$X11_JNILIBS/arm64-v8a/libXlorie.so"

echo ""
echo "✅ Done. libXlorie.so updated in x11-server/src/main/jniLibs/"
echo "   Run ./gradlew assembleDebug to build the APK."
