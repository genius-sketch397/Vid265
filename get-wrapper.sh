#!/bin/sh
# Download the official Gradle 8.7 wrapper files and verify the wrapper JAR.
set -eu

VERSION="8.7"
EXPECTED_JAR_SHA256="cb0da6751c2b753a16ac168bb354870ebb1e162e9083f116729cec9c781156b8"
BASE="https://raw.githubusercontent.com/gradle/gradle/v8.7.0"

if ! command -v curl >/dev/null 2>&1; then
  echo "curl is required. Run this script from a shell that includes curl." >&2
  exit 1
fi

ROOT=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' 0 HUP INT TERM

curl -fL --retry 3 "$BASE/gradle/wrapper/gradle-wrapper.jar" -o "$TMP/gradle-wrapper.jar"
curl -fL --retry 3 "$BASE/gradlew" -o "$TMP/gradlew"
curl -fL --retry 3 "$BASE/gradlew.bat" -o "$TMP/gradlew.bat"

if command -v sha256sum >/dev/null 2>&1; then
  ACTUAL=$(sha256sum "$TMP/gradle-wrapper.jar" | awk '{print $1}')
elif command -v shasum >/dev/null 2>&1; then
  ACTUAL=$(shasum -a 256 "$TMP/gradle-wrapper.jar" | awk '{print $1}')
else
  echo "sha256sum or shasum is required to verify the Gradle wrapper JAR." >&2
  exit 1
fi

if [ "$ACTUAL" != "$EXPECTED_JAR_SHA256" ]; then
  echo "Gradle wrapper JAR checksum mismatch; refusing to install it." >&2
  echo "Expected: $EXPECTED_JAR_SHA256" >&2
  echo "Actual:   $ACTUAL" >&2
  exit 1
fi

mkdir -p "$ROOT/gradle/wrapper"
mv "$TMP/gradle-wrapper.jar" "$ROOT/gradle/wrapper/gradle-wrapper.jar"
mv "$TMP/gradlew" "$ROOT/gradlew"
mv "$TMP/gradlew.bat" "$ROOT/gradlew.bat"
chmod +x "$ROOT/gradlew"

echo "Official Gradle $VERSION wrapper installed and checksum verified."
echo "Build with: ./gradlew assembleDebug"
