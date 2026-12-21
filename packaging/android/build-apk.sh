#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$ROOT_DIR"

ANDROID_SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-/usr/local/lib/android/sdk}}"
BUILD_TOOLS_DIR="$(find "$ANDROID_SDK/build-tools" -mindepth 1 -maxdepth 1 -type d | sort -V | tail -n 1)"
PLATFORM_DIR="$(find "$ANDROID_SDK/platforms" -mindepth 1 -maxdepth 1 -type d -name 'android-*' | sort -V | tail -n 1)"

ANDROID_JAR="$PLATFORM_DIR/android.jar"
AAPT2="$BUILD_TOOLS_DIR/aapt2"
D8="$BUILD_TOOLS_DIR/d8"
ZIPALIGN="$BUILD_TOOLS_DIR/zipalign"
APKSIGNER="$BUILD_TOOLS_DIR/apksigner"

export CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS="-C link-arg=-Wl,-z,max-page-size=16384 ${CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS:-}"
cargo ndk -t arm64-v8a --platform 26 build --release -p craft-launcher-android

SO_PATH="$ROOT_DIR/target/aarch64-linux-android/release/libcraft_launcher_android.so"
WORK_DIR="$ROOT_DIR/target/android-apk-build"
OUT_DIR="$ROOT_DIR/dist/android"
rm -rf "$WORK_DIR"
mkdir -p "$WORK_DIR/classes" "$WORK_DIR/dex" "$WORK_DIR/res/mipmap-mdpi" "$WORK_DIR/res/mipmap-xhdpi" "$WORK_DIR/res/mipmap-xxhdpi" "$WORK_DIR/res/mipmap-xxxhdpi" "$WORK_DIR/lib/arm64-v8a" "$OUT_DIR"

cp "$ROOT_DIR/assets/app-icon/hicolor/48x48/apps/ai.storyteller.artcraft-launcher.png"   "$WORK_DIR/res/mipmap-mdpi/ic_launcher.png"
cp "$ROOT_DIR/assets/app-icon/hicolor/128x128/apps/ai.storyteller.artcraft-launcher.png" "$WORK_DIR/res/mipmap-xhdpi/ic_launcher.png"
cp "$ROOT_DIR/assets/app-icon/hicolor/256x256/apps/ai.storyteller.artcraft-launcher.png" "$WORK_DIR/res/mipmap-xxhdpi/ic_launcher.png"
cp "$ROOT_DIR/assets/app-icon/hicolor/512x512/apps/ai.storyteller.artcraft-launcher.png" "$WORK_DIR/res/mipmap-xxxhdpi/ic_launcher.png"

javac --release 11 -cp "$ANDROID_JAR" -d "$WORK_DIR/classes" \
  "$ROOT_DIR/packaging/android/java/ai/storyteller/craftlauncher/CraftLauncherActivity.java" \
  "$ROOT_DIR/packaging/android/java/ai/storyteller/craftlauncher/CraftLinkProvider.java" \
  "$ROOT_DIR/packaging/android/java/ai/storyteller/craftlauncher/DownloadService.java"

find "$WORK_DIR/classes" -name '*.class' -print0 | xargs -0 "$D8" --min-api 26 --lib "$ANDROID_JAR" --output "$WORK_DIR/dex"

"$AAPT2" compile --dir "$WORK_DIR/res" -o "$WORK_DIR/res.zip"
MANIFEST_PATH="$WORK_DIR/AndroidManifest.xml"
cp "$ROOT_DIR/packaging/android/AndroidManifest.xml" "$MANIFEST_PATH"
VERSION_ARGS=()
if [[ -n "${ANDROID_VERSION_CODE:-}" ]]; then
  sed -i -E "s/android:versionCode=\"[^\"]*\"/android:versionCode=\"${ANDROID_VERSION_CODE}\"/" "$MANIFEST_PATH"
  VERSION_ARGS+=(--version-code "$ANDROID_VERSION_CODE")
fi
if [[ -n "${ANDROID_VERSION_NAME:-}" ]]; then
  sed -i -E "s/android:versionName=\"[^\"]*\"/android:versionName=\"${ANDROID_VERSION_NAME}\"/" "$MANIFEST_PATH"
  VERSION_ARGS+=(--version-name "$ANDROID_VERSION_NAME")
fi
"$AAPT2" link \
  "${VERSION_ARGS[@]+"${VERSION_ARGS[@]}"}" \
  -o "$WORK_DIR/unaligned.apk" \
  --manifest "$MANIFEST_PATH" \
  -I "$ANDROID_JAR" \
  "$WORK_DIR/res.zip" \
  --auto-add-overlay

cp "$WORK_DIR/dex/classes.dex" "$WORK_DIR/classes.dex"
cp "$SO_PATH" "$WORK_DIR/lib/arm64-v8a/libcraft_launcher_android.so"
LLVM_STRIP="$(find "${ANDROID_NDK_HOME:-$ANDROID_SDK/ndk}" -name llvm-strip -type f 2>/dev/null | head -n 1 || true)"
if [[ -n "$LLVM_STRIP" ]]; then
  echo "Stripping debug symbols with $LLVM_STRIP"
  "$LLVM_STRIP" --strip-unneeded "$WORK_DIR/lib/arm64-v8a/libcraft_launcher_android.so"
fi

(
  cd "$WORK_DIR"
  zip -u "$WORK_DIR/unaligned.apk" classes.dex
  zip -u -0 "$WORK_DIR/unaligned.apk" lib/arm64-v8a/libcraft_launcher_android.so
)

"$ZIPALIGN" -P 16 -f 4 "$WORK_DIR/unaligned.apk" "$WORK_DIR/aligned.apk"

KEYSTORE="$WORK_DIR/debug.keystore"
STOREPASS="${ANDROID_SIGNING_STOREPASS:-android}"
KEYPASS="${ANDROID_SIGNING_KEYPASS:-$STOREPASS}"
KEY_ALIAS="${ANDROID_SIGNING_KEY_ALIAS:-androiddebugkey}"
if [[ -n "${ANDROID_SIGNING_KEYSTORE_B64:-}" ]]; then
  printf '%s' "$ANDROID_SIGNING_KEYSTORE_B64" | base64 --decode > "$KEYSTORE"
  echo "Using persistent Android signing keystore from ANDROID_SIGNING_KEYSTORE_B64"
else
  keytool -genkeypair -v -keystore "$KEYSTORE" -storepass "$STOREPASS" -alias "$KEY_ALIAS" \
    -keypass "$KEYPASS" -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=CraftLauncher Tablet Debug,O=Storytold,C=US" >/dev/null 2>&1
  echo "WARNING: generated an ephemeral signing key; configure ANDROID_SIGNING_KEYSTORE_B64 for updates" >&2
fi

OUT_APK="$OUT_DIR/craftlauncher-android-tablet-arm64.apk"
"$APKSIGNER" sign \
  --ks "$KEYSTORE" \
  --ks-pass "pass:$STOREPASS" \
  --ks-key-alias "$KEY_ALIAS" \
  --key-pass "pass:$KEYPASS" \
  --out "$OUT_APK" \
  "$WORK_DIR/aligned.apk"

"$ZIPALIGN" -c -P 16 -v 4 "$OUT_APK"
unzip -tq "$OUT_APK"
"$APKSIGNER" verify --verbose --print-certs "$OUT_APK"
unzip -p "$OUT_APK" lib/arm64-v8a/libcraft_launcher_android.so > "$WORK_DIR/verified.so"
readelf -lW "$WORK_DIR/verified.so" | awk '$1 == "LOAD" { if ($NF != "0x4000") { print "Invalid ELF PT_LOAD alignment: " $NF > "/dev/stderr"; bad=1 } } END { if (bad) exit 1 }'
"$AAPT2" dump badging "$OUT_APK" | grep -F "package: name='ai.storyteller.craftlauncher.tablet'"
"$AAPT2" dump badging "$OUT_APK" | grep -F "native-code: 'arm64-v8a'"
if [[ -n "${ANDROID_VERSION_NAME:-}" ]]; then
  "$AAPT2" dump badging "$OUT_APK" | grep -F "versionName='${ANDROID_VERSION_NAME}'"
fi
echo "Built APK: $OUT_APK"
