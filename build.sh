#!/usr/bin/env bash
set -euo pipefail

DIR="$(cd "$(dirname "$0")" && pwd)"
SDK="${ANDROID_HOME:-$HOME/Android/Sdk}"
BT="$(ls -d "$SDK"/build-tools/* | sort -V | tail -n 1)"
AJAR="$(ls "$SDK"/platforms/android-*/android.jar | sort -V | tail -n 1)"

rm -rf "$DIR/build"
mkdir -p "$DIR/build/classes" "$DIR/build/dex"

SRCS=$(find "$DIR/src" -path "$DIR/src/test" -prune -o -name '*.java' -print)
javac --release 11 -cp "$AJAR" -d "$DIR/build/classes" $SRCS
"$BT/d8" --min-api 28 --lib "$AJAR" --output "$DIR/build/dex" $(find "$DIR/build/classes" -name '*.class')
sed 's|<manifest |<manifest package="com.chrisuthe.dashcam" android:versionCode="1" android:versionName="0.1" |' "$DIR/AndroidManifest.xml" > "$DIR/build/AndroidManifest.xml"
"$BT/aapt2" link -o "$DIR/build/unsigned.apk" -I "$AJAR" --min-sdk-version 28 --target-sdk-version 33 --manifest "$DIR/build/AndroidManifest.xml"

(cd "$DIR/build/dex" && zip -q "$DIR/build/unsigned.apk" classes.dex)
"$BT/zipalign" -f 4 "$DIR/build/unsigned.apk" "$DIR/build/aligned.apk"

KEYSTORE="$DIR/debug.jks"
if [ ! -f "$KEYSTORE" ]; then
  keytool -genkeypair -keystore "$KEYSTORE" -storepass android -alias debug -keypass android \
    -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=WK2Dashcam,O=Local" >/dev/null 2>&1
fi

"$BT/apksigner" sign --ks "$KEYSTORE" --ks-pass pass:android --out "$DIR/dashcam.apk" "$DIR/build/aligned.apk"
echo "Built: $DIR/dashcam.apk"
