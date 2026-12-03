#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
SDK="/c/dev/android-sdk"
BT="$SDK/build-tools/36.0.0"
AJ="$SDK/platforms/android-34/android.jar"
APP="$ROOT/android-build/app"
BUILD="$ROOT/android-build/build"
KS="$ROOT/mofen.keystore"
OUT="$ROOT/mofen-app.apk"
KS_PASS="${MOLIN_KEYSTORE_PASS:-}"
if [ -z "$KS_PASS" ]; then
  echo "Set MOLIN_KEYSTORE_PASS before building (keystore password is not committed)." >&2
  exit 1
fi

VERSION_CODE=6
VERSION_NAME="1.2.3"

rm -rf "$BUILD"
mkdir -p "$BUILD/classes" "$BUILD/gen" "$BUILD/dex"

python -I "$ROOT/tools/build_app_html.py"

"$BT/aapt2.exe" compile --dir "$APP/res" -o "$BUILD/res.zip"
"$BT/aapt2.exe" link \
  -o "$BUILD/unsigned.apk" \
  -I "$AJ" \
  --manifest "$APP/AndroidManifest.xml" \
  -R "$BUILD/res.zip" \
  --auto-add-overlay \
  -A "$APP/assets" \
  --java "$BUILD/gen" \
  --min-sdk-version 24 \
  --target-sdk-version 34 \
  --version-code "$VERSION_CODE" \
  --version-name "$VERSION_NAME"

cd "$ROOT"
find "android-build/app/src" "android-build/build/gen" -name '*.java' > "android-build/build/sources.txt"
javac -encoding UTF-8 -source 8 -target 8 \
  -classpath "$AJ" \
  -d "android-build/build/classes" \
  @"android-build/build/sources.txt"

find "android-build/build/classes" -name '*.class' > "android-build/build/classes.txt"
"$BT/d8.bat" --lib "$AJ" --min-api 24 --output "$BUILD/dex" @"android-build/build/classes.txt"

cp "$BUILD/unsigned.apk" "$BUILD/withdex.apk"
jar uf "$BUILD/withdex.apk" -C "$BUILD/dex" classes.dex
"$BT/zipalign.exe" -f 4 "$BUILD/withdex.apk" "$BUILD/aligned.apk"

"$BT/apksigner.bat" sign \
  --ks "$KS" \
  --ks-key-alias mofen \
  --ks-pass "pass:$KS_PASS" \
  --key-pass "pass:$KS_PASS" \
  --out "$OUT" \
  "$BUILD/aligned.apk"

"$BT/apksigner.bat" verify --verbose "$OUT"
"$BT/aapt2.exe" dump badging "$OUT" | head -6
ls -lh "$OUT"
