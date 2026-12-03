#!/usr/bin/env bash
# Builds GPS Guard without Gradle, using only the Android SDK build tools.
# Usage: ./build.sh            -> build/gpsguard.apk
#        ./build.sh install    -> build + adb install -r
set -euo pipefail
cd "$(dirname "$0")"

SDK="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
PLATFORM="${PLATFORM:-android-35}"
BT_VER="${BUILD_TOOLS:-$(ls "$SDK/build-tools" | sort -V | tail -1)}"
BT="$SDK/build-tools/$BT_VER"
ANDROID_JAR="$SDK/platforms/$PLATFORM/android.jar"

if [[ -z "${JAVA_HOME:-}" ]]; then
  for j in /opt/homebrew/opt/openjdk@17 /opt/homebrew/opt/openjdk /usr/local/opt/openjdk@17; do
    [[ -x "$j/bin/javac" ]] && export JAVA_HOME="$j" && break
  done
fi
export PATH="$JAVA_HOME/bin:$PATH"

OUT=build
rm -rf "$OUT" && mkdir -p "$OUT/classes" "$OUT/dex"

echo "› aapt2 link (manifest)"
"$BT/aapt2" link -o "$OUT/base.apk" --manifest AndroidManifest.xml -I "$ANDROID_JAR" -A assets \
  --min-sdk-version 34 --target-sdk-version 35 --version-code 1 --version-name 1.0

echo "› javac"
javac -nowarn -source 11 -target 11 -Xlint:-options -encoding UTF-8 \
  -classpath "$ANDROID_JAR" -d "$OUT/classes" $(find src -name '*.java')

echo "› d8"
"$BT/d8" --release --min-api 34 --lib "$ANDROID_JAR" --output "$OUT/dex" $(find "$OUT/classes" -name '*.class')

echo "› package"
cp "$OUT/base.apk" "$OUT/unsigned.apk"
(cd "$OUT/dex" && zip -q -j ../unsigned.apk classes.dex)
"$BT/zipalign" -f 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"

KS="${KEYSTORE:-$HOME/.android/gpsguard-debug.keystore}"
if [[ ! -f "$KS" ]]; then
  echo "› creating local signing key $KS"
  mkdir -p "$(dirname "$KS")"
  keytool -genkeypair -keystore "$KS" -storepass android -keypass android -alias gpsguard \
    -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=GPS Guard" >/dev/null 2>&1
fi
"$BT/apksigner" sign --ks "$KS" --ks-pass pass:android --key-pass pass:android \
  --out "$OUT/gpsguard.apk" "$OUT/aligned.apk"
echo "✓ $OUT/gpsguard.apk"

if [[ "${1:-}" == "install" ]]; then
  adb install -r "$OUT/gpsguard.apk"
fi
