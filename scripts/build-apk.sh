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
for tool in aapt zipalign apksigner; do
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
  if ! command -v javac >/dev/null 2>&1; then
    echo "Set JAVA_HOME or install JDK 17." >&2
    exit 2
  fi
  JAVAC_PATH="$(readlink -f "$(command -v javac)")"
  export JAVA_HOME="$(dirname "$(dirname "$JAVAC_PATH")")"
fi
export PATH="$JAVA_HOME/bin:$BUILD_TOOLS:$PATH"

GRADLE_BIN="${GRADLE_BIN:-gradle}"
if ! command -v "$GRADLE_BIN" >/dev/null 2>&1; then
  echo "Gradle 8.9 is required (or use Android Studio's Gradle wrapper)." >&2
  exit 2
fi

APP_VERSION_CODE="${VERSION_CODE:-$(sed -n "s/^[[:space:]]*versionCode[[:space:]]*\([0-9][0-9]*\).*/\1/p" "$APP/build.gradle" | head -n 1)}"
APP_VERSION_NAME="${VERSION_NAME:-$(sed -n "s/^[[:space:]]*versionName[[:space:]]*'\([^']*\)'.*/\1/p" "$APP/build.gradle" | head -n 1)}"
if [[ -z "$APP_VERSION_CODE" || -z "$APP_VERSION_NAME" ]]; then
  echo "Could not read versionCode/versionName from app/build.gradle." >&2
  exit 2
fi

WORK="$APP/build/manual"
OUT="$ROOT/release"
mkdir -p "$WORK" "$OUT"

printf 'Building Narezka Bot %s (versionCode %s) with Android Gradle Plugin...\n' \
  "$APP_VERSION_NAME" "$APP_VERSION_CODE"
(cd "$ROOT" && "$GRADLE_BIN" --no-daemon --stacktrace :app:assembleRelease)

UNSIGNED="$APP/build/outputs/apk/release/app-release-unsigned.apk"
if [[ ! -s "$UNSIGNED" ]]; then
  echo "Gradle did not produce the expected APK: $UNSIGNED" >&2
  exit 2
fi

ALIGNED="$WORK/narezka-aligned.apk"
"$BUILD_TOOLS/zipalign" -f -p 4 "$UNSIGNED" "$ALIGNED"

KEYSTORE="${NAREZKA_KEYSTORE:-$WORK/narezka-local-release.keystore}"
if [[ -n "${NAREZKA_KEYSTORE_BASE64:-}" ]]; then
  KEYSTORE="$WORK/narezka-ci-release.keystore"
  printf '%s' "$NAREZKA_KEYSTORE_BASE64" | base64 --decode > "$KEYSTORE"
fi
KEY_ALIAS="${NAREZKA_KEY_ALIAS:-narezka-local}"
STORE_PASS="${NAREZKA_KEYSTORE_PASSWORD:-android}"
KEY_PASS="${NAREZKA_KEY_PASSWORD:-$STORE_PASS}"
if [[ ! -f "$KEYSTORE" ]]; then
  mkdir -p "$(dirname "$KEYSTORE")"
  "$JAVA_HOME/bin/keytool" -genkeypair -noprompt \
    -keystore "$KEYSTORE" -storetype PKCS12 \
    -storepass "$STORE_PASS" -keypass "$KEY_PASS" \
    -alias "$KEY_ALIAS" -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=Narezka Bot, OU=Local Build, O=Narezka, L=Homyel, ST=Homyel Voblast, C=BY" >/dev/null
fi

APK="$OUT/narezka-bot-${APP_VERSION_NAME}-android12.apk"
"$BUILD_TOOLS/apksigner" sign \
  --ks "$KEYSTORE" --ks-key-alias "$KEY_ALIAS" \
  --ks-pass "pass:$STORE_PASS" --key-pass "pass:$KEY_PASS" \
  --v4-signing-enabled false \
  --out "$APK" "$ALIGNED"
"$BUILD_TOOLS/zipalign" -c -v 4 "$APK"
"$BUILD_TOOLS/apksigner" verify --verbose "$APK"
"$BUILD_TOOLS/aapt" dump badging "$APK" | grep -F "package: name='com.narezkabot.app' versionCode='${APP_VERSION_CODE}' versionName='${APP_VERSION_NAME}'"
sha256sum "$APK"
echo "APK ready: $APK"
