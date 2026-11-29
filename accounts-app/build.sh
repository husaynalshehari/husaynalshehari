#!/usr/bin/env bash
# Builds «قائمة الحسابات» (accounts.apk) with the Android SDK's own tools, without Gradle:
# aapt2 (resources and manifest) -> javac -> d8 (dex) -> zipalign -> apksigner.
# It is signed with the extractor's key (../extract-app/signing.jks, never in the repository; its password in
# EXTRACT_KEY_PASS), so that each new version installs over the last one.
set -euo pipefail
cd "$(dirname "$0")"

SDK=${ANDROID_SDK_ROOT:-/opt/android-sdk}
TOOLS=$SDK/build-tools/35.0.0
ANDROID_JAR=$SDK/platforms/android-35/android.jar
OUT=build
KEYSTORE=${KEYSTORE:-../extract-app/signing.jks}
: "${EXTRACT_KEY_PASS:?set EXTRACT_KEY_PASS to the password of the signing key}"
[ -f "$KEYSTORE" ] || { echo "the signing key is missing: $KEYSTORE"; exit 1; }

rm -rf "$OUT"
mkdir -p "$OUT/gen" "$OUT/classes" "$OUT/dex" "$OUT/test"

# The file reading needs no phone: it is checked first.
javac -encoding UTF-8 -d "$OUT/test" src/app/tg/accounts/Lists.java test/ListsTest.java
java -cp "$OUT/test" app.tg.accounts.ListsTest

"$TOOLS/aapt2" compile --dir res -o "$OUT/res.zip"
"$TOOLS/aapt2" link -o "$OUT/base.apk" -I "$ANDROID_JAR" --manifest AndroidManifest.xml \
    --java "$OUT/gen" "$OUT/res.zip"

javac -encoding UTF-8 -source 8 -target 8 -Xlint:-options -bootclasspath "$ANDROID_JAR" -classpath "$TOOLS/core-lambda-stubs.jar" \
    -d "$OUT/classes" $(find src "$OUT/gen" -name '*.java')
(cd "$OUT/classes" && jar cf ../classes.jar .)
"$TOOLS/d8" --release --min-api 26 --lib "$ANDROID_JAR" --output "$OUT/dex" "$OUT/classes.jar"

cp "$OUT/base.apk" "$OUT/unsigned.apk"
(cd "$OUT/dex" && zip -q -X ../unsigned.apk classes.dex)
"$TOOLS/zipalign" -p -f 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"
"$TOOLS/apksigner" sign --ks "$KEYSTORE" --ks-pass env:EXTRACT_KEY_PASS --key-pass env:EXTRACT_KEY_PASS \
    --out "$OUT/accounts.apk" "$OUT/aligned.apk"
"$TOOLS/apksigner" verify "$OUT/accounts.apk"
echo "built: $OUT/accounts.apk"
