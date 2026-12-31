#!/usr/bin/env bash
set -euo pipefail

MOD_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

if [ -z "${JAVA_HOME:-}" ]; then
  JAVA_HOME="$(dirname "$(dirname "$(command -v javac)")")"
fi
if [ -z "${ANDROID_HOME:-}" ]; then
  if [ -d "${HOME}/Android/Sdk" ]; then
    ANDROID_HOME="${HOME}/Android/Sdk"
  elif [ -d "/data/android-sdk" ]; then
    ANDROID_HOME="/data/android-sdk"
  else
    echo "[ERROR] Please set ANDROID_HOME"
    exit 1
  fi
fi

BUILD_TOOLS="${BUILD_TOOLS:-$(find "$ANDROID_HOME/build-tools" -mindepth 1 -maxdepth 1 -type d | sort -V | tail -n 1)}"
PLATFORM_JAR="${PLATFORM_JAR:-$(find "$ANDROID_HOME/platforms" -mindepth 2 -maxdepth 2 -name android.jar | sort -V | tail -n 1)}"
XPOSED_API_JAR="${XPOSED_API_JAR:-$MOD_DIR/libs/XposedBridgeApi-82.jar}"

export PATH="$JAVA_HOME/bin:$BUILD_TOOLS:$PATH"

if [ ! -f "$XPOSED_API_JAR" ]; then
  echo "[ERROR] Missing Xposed API jar: $XPOSED_API_JAR"
  exit 1
fi

OUT_DIR="$MOD_DIR/build"
rm -rf "$OUT_DIR"
mkdir -p "$OUT_DIR/res_compiled" "$OUT_DIR/gen" "$OUT_DIR/classes" "$OUT_DIR/dex" "$OUT_DIR/apk"

echo "[1/6] Compiling resources with aapt2..."
aapt2 compile --dir "$MOD_DIR/res" -o "$OUT_DIR/res_compiled/res.zip"

echo "[2/6] Linking resources..."
aapt2 link \
  -I "$PLATFORM_JAR" \
  --manifest "$MOD_DIR/AndroidManifest.xml" \
  -A "$MOD_DIR/assets" \
  --java "$OUT_DIR/gen" \
  --auto-add-overlay \
  -o "$OUT_DIR/apk/unsigned.apk" \
  "$OUT_DIR/res_compiled/res.zip"

echo "[3/6] Compiling Java sources (Xposed API is compileOnly)..."
javac \
  --release 11 \
  -encoding UTF-8 \
  -cp "$PLATFORM_JAR:$XPOSED_API_JAR" \
  -d "$OUT_DIR/classes" \
  $(find "$OUT_DIR/gen" "$MOD_DIR/src" -name '*.java' | sort)

echo "[4/6] Converting module classes to DEX with d8..."
d8 \
  --min-api 26 \
  --lib "$PLATFORM_JAR" \
  --classpath "$XPOSED_API_JAR" \
  --output "$OUT_DIR/dex" \
  $(find "$OUT_DIR/classes" -name '*.class' | sort)

echo "[5/6] Packing classes.dex and aligning APK..."
(cd "$OUT_DIR/dex" && zip -q -u "$OUT_DIR/apk/unsigned.apk" classes.dex)
zipalign -f -p 4 "$OUT_DIR/apk/unsigned.apk" "$OUT_DIR/apk/aligned.apk"

KEYSTORE="${KEYSTORE_PATH:-$HOME/.android/debug.keystore}"
KEY_ALIAS="${KEY_ALIAS:-androiddebugkey}"
KEYSTORE_PASS="${KEYSTORE_PASS:-android}"
KEY_PASS="${KEY_PASS:-android}"

if [ ! -f "$KEYSTORE" ]; then
  echo "[ERROR] Keystore not found: $KEYSTORE (set KEYSTORE_PATH or generate a debug keystore)"
  exit 1
fi

FINAL_APK="$OUT_DIR/apk/cx-imgfix-v1.1.1.apk"
echo "[6/6] Signing APK..."
apksigner sign \
  --ks "$KEYSTORE" \
  --ks-key-alias "$KEY_ALIAS" \
  --ks-pass "pass:$KEYSTORE_PASS" \
  --key-pass "pass:$KEY_PASS" \
  --out "$FINAL_APK" \
  "$OUT_DIR/apk/aligned.apk"

apksigner verify --verbose "$FINAL_APK" | head -n 6
ls -lh "$FINAL_APK"
