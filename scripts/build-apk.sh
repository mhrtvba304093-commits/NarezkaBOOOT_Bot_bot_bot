#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
APP="$ROOT/app"
SDK_ROOT="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [[ -z "$SDK_ROOT" ]]; then
  echo "Set ANDROID_HOME or ANDROID_SDK_ROOT to an Android SDK directory." >&2
  exit 2
fi

BUILD_TOOLS_VERSION="${BUILD_TOOLS_VERSION:-34.0.0}"
PLATFORM_VERSION="${PLATFORM_VERSION:-34}"
BUILD_TOOLS="$SDK_ROOT/build-tools/$BUILD_TOOLS_VERSION"
ANDROID_JAR="$SDK_ROOT/platforms/android-$PLATFORM_VERSION/android.jar"
for tool in aapt d8 zipalign apksigner; do
  if [[ ! -x "$BUILD_TOOLS/$tool" ]]; then
    echo "Missing Android build tool: $BUILD_TOOLS/$tool" >&2
    exit 2
  fi
done
if [[ ! -f "$ANDROID_JAR" ]]; then
  echo "Missing Android platform: $ANDROID_JAR" >&2
  exit 2
fi
if [[ -z "${JAVA_HOME:-}" ]]; then
  JAVAC_PATH="$(readlink -f "$(command -v javac)")"
  export JAVA_HOME="$(dirname "$(dirname "$JAVAC_PATH")")"
fi
export PATH="$JAVA_HOME/bin:$BUILD_TOOLS:$PATH"

WORK="$APP/build/manual"
OUT="$ROOT/release"
mkdir -p "$WORK/classes" "$WORK/dex" "$OUT"
rm -rf "$WORK/classes" "$WORK/dex"
mkdir -p "$WORK/classes" "$WORK/dex"

# AGP supplies the package from `namespace`; the standalone aapt tool needs it in the manifest.
sed 's@<manifest xmlns:android="http://schemas.android.com/apk/res/android">@<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="com.narezkabot.app">@' \
  "$APP/src/main/AndroidManifest.xml" > "$WORK/AndroidManifest.xml"

"$BUILD_TOOLS/aapt" package -f \
  -M "$WORK/AndroidManifest.xml" \
  -S "$APP/src/main/res" \
  -A "$APP/src/main/assets" \
  -I "$ANDROID_JAR" \
  --min-sdk-version 31 --target-sdk-version 34 \
  --version-code 1 --version-name 1.0.0 --replace-version \
  -0 mp4 \
  -F "$WORK/base.apk"

mapfile -d '' JAVA_SOURCES < <(find "$APP/src/main/java" -name '*.java' -print0)
if [[ ${#JAVA_SOURCES[@]} -eq 0 ]]; then
  echo "No Java sources found." >&2
  exit 2
fi
"$JAVA_HOME/bin/javac" -encoding UTF-8 -source 8 -target 8 -Xlint:-options \
  -classpath "$ANDROID_JAR" -d "$WORK/classes" "${JAVA_SOURCES[@]}"

mapfile -d '' CLASS_FILES < <(find "$WORK/classes" -name '*.class' -print0)
"$BUILD_TOOLS/d8" --min-api 31 --lib "$ANDROID_JAR" --output "$WORK/dex" "${CLASS_FILES[@]}"

UNALIGNED="$WORK/narezka-unaligned.apk"
ALIGNED="$WORK/narezka-aligned.apk"
cp "$WORK/base.apk" "$UNALIGNED"
(cd "$WORK/dex" && zip -q -u "$UNALIGNED" classes.dex)
"$BUILD_TOOLS/zipalign" -f -p 4 "$UNALIGNED" "$ALIGNED"

KEYSTORE="${NAREZKA_KEYSTORE:-$WORK/narezka-local-release.keystore}"
KEY_ALIAS="${NAREZKA_KEY_ALIAS:-narezka-local}"
STORE_PASS="${NAREZKA_KEYSTORE_PASSWORD:-android}"
KEY_PASS="${NAREZKA_KEY_PASSWORD:-android}"
if [[ ! -f "$KEYSTORE" ]]; then
  mkdir -p "$(dirname "$KEYSTORE")"
  "$JAVA_HOME/bin/keytool" -genkeypair -noprompt \
    -keystore "$KEYSTORE" -storetype PKCS12 \
    -storepass "$STORE_PASS" -keypass "$KEY_PASS" \
    -alias "$KEY_ALIAS" -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=Narezka Bot, OU=Local Build, O=Narezka, L=Homyel, ST=Homyel Voblast, C=BY" >/dev/null
fi

APK="$OUT/narezka-bot-1.0.0-android12+.apk"
"$BUILD_TOOLS/apksigner" sign \
  --ks "$KEYSTORE" --ks-key-alias "$KEY_ALIAS" \
  --ks-pass "pass:$STORE_PASS" --key-pass "pass:$KEY_PASS" \
  --v4-signing-enabled false \
  --out "$APK" "$ALIGNED"
"$BUILD_TOOLS/apksigner" verify --verbose "$APK"
echo "APK ready: $APK"
