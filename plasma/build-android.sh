#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUT="$ROOT/.build/plasma-android"
export ANDROID_HOME="${ANDROID_HOME:-/nix/store/xyg7ljdki3brjn6zbi5fj1br4fwj6k2m-androidsdk/libexec/android-sdk}"
export ANDROID_NDK_HOME="${ANDROID_NDK_HOME:-$ANDROID_HOME/ndk/27.1.12297006}"
export JAVA_HOME="${JAVA_HOME:-/nix/store/riggdjaxhxdg4xglph67i55g8kwndv8l-openjdk-21.0.13.1+2}"
SDK="$ANDROID_HOME"
NDK="$ANDROID_NDK_HOME"
JDK="$JAVA_HOME"
TOOLS="$SDK/build-tools/${BUILD_TOOLS:-36.0.0}"
PLATFORM="$SDK/platforms/android-36/android.jar"
CLANG_BIN="$(echo "$NDK"/toolchains/llvm/prebuilt/*/bin)"
export PATH="$JDK/bin:$SDK/platform-tools:$TOOLS:$PATH"

LIB_DIR="$OUT/apk/lib/arm64-v8a"
rm -rf "$OUT/apk" "$OUT/classes" "$OUT/assets" "$OUT/res.zip" "$OUT/unsigned.apk" "$OUT/aligned.apk"
mkdir -p "$LIB_DIR" "$OUT/classes" "$OUT/assets"

echo "[1/7] Compiling Blood layout engine (liblayout.so, arm64)..."
(cd "$ROOT/plasma/layout" && blood build layout --release --rt-prefix bnl --emit cdylib --target android-arm64 -o "$LIB_DIR/liblayout.so")

echo "[2/7] Compiling Bloodify app logic (libbloodapp.so, arm64)..."
(cd "$ROOT" && blood build bn_host --release --emit cdylib --target android-arm64 -o "$LIB_DIR/libbloodapp.so")

echo "[3/7] Compiling native JNI bridge (libbloodnative.so, arm64)..."
"$CLANG_BIN/clang" \
  --target=aarch64-linux-android28 \
  -I"$ROOT/plasma/android" \
  -I"$ROOT/plasma/layout" \
  -O2 -fPIC -shared \
  -Wl,-z,max-page-size=16384 \
  "$ROOT/plasma/android/bridge.c" \
  "$ROOT/plasma/layout/adapter.c" \
  -Wl,--no-undefined \
  -L"$LIB_DIR" -lbloodapp -llayout -lm -llog \
  -o "$LIB_DIR/libbloodnative.so"

"$CLANG_BIN/llvm-strip" --strip-unneeded "$LIB_DIR/liblayout.so" "$LIB_DIR/libbloodapp.so" "$LIB_DIR/libbloodnative.so"

echo "[4/7] Packaging Android resources & tab assets (aapt2)..."
cp "$ROOT/assets"/home*.png "$ROOT/assets"/search*.png "$ROOT/assets"/library*.png "$OUT/assets/"
"$TOOLS/aapt2" compile --dir "$ROOT/plasma/android/res" -o "$OUT/res.zip"
"$TOOLS/aapt2" link \
  -I "$PLATFORM" \
  --manifest "$ROOT/plasma/android/AndroidManifest.xml" \
  -A "$OUT/assets" \
  -R "$OUT/res.zip" \
  --auto-add-overlay \
  -o "$OUT/unsigned.apk"

echo "[5/7] Compiling pure-Java Plasma Android host (javac + d8)..."
javac --release 11 -classpath "$PLATFORM" -d "$OUT/classes" "$ROOT/plasma/android/src/com/bloodify/app"/*.java
jar cf "$OUT/classes.jar" -C "$OUT/classes" .
"$TOOLS/d8" --release --min-api 28 --lib "$PLATFORM" --output "$OUT/apk" "$OUT/classes.jar"

echo "[6/7] Assembling & zipaligning APK..."
python3 - "$OUT/unsigned.apk" "$OUT/apk" <<'PY'
import os, sys, zipfile
apk_path, src_dir = sys.argv[1], sys.argv[2]
with zipfile.ZipFile(apk_path, 'a', compression=zipfile.ZIP_DEFLATED, compresslevel=9) as zf:
    for root, _, files in os.walk(src_dir):
        for fn in sorted(files):
            full = os.path.join(root, fn)
            rel = os.path.relpath(full, src_dir)
            zf.write(full, rel)
PY
"$TOOLS/zipalign" -f -p 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"

echo "[7/7] Signing & verifying Bloodify Plasma APK..."
KEY="${KEYSTORE_PATH:-$OUT/bloodify-release.keystore}"
KEY_PASS="${KEYSTORE_PASSWORD:-bloodify}"
KEY_ALIAS="${KEY_ALIAS:-bloodify}"
KEY_KEY_PASS="${KEY_PASSWORD:-$KEY_PASS}"
if [ ! -f "$KEY" ]; then
  mkdir -p "$(dirname "$KEY")"
  keytool -genkeypair -keystore "$KEY" -alias "$KEY_ALIAS" -storepass "$KEY_PASS" -keypass "$KEY_KEY_PASS" \
    -keyalg RSA -keysize 2048 -validity 3650 -dname "CN=Bloodify, O=Bloodify" >/dev/null 2>&1
fi
VERSION="${APP_VERSION:-v1.0.0}"
case "$VERSION" in
  v*) ;;
  *) VERSION="v$VERSION" ;;
esac
OUT_APK="$ROOT/Bloodify-${VERSION}-arm64-v8a.apk"
"$TOOLS/apksigner" sign --v4-signing-enabled false --ks "$KEY" --ks-key-alias "$KEY_ALIAS" \
  --ks-pass "pass:$KEY_PASS" --key-pass "pass:$KEY_KEY_PASS" --out "$OUT_APK" "$OUT/aligned.apk"
"$TOOLS/apksigner" verify --print-certs "$OUT_APK"

ls -lh "$OUT_APK"
echo "SUCCESS: $OUT_APK"
if [ -n "${GITHUB_OUTPUT:-}" ]; then
  echo "apk_path=$OUT_APK" >> "$GITHUB_OUTPUT"
fi
