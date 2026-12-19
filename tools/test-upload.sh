#!/usr/bin/env bash
# Disposable AVD only. Run after installing the lab-signed release.
set -euo pipefail
test "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" = 1
: "${ANDROID_SERIAL:?}" "${LAB_STORE:?}" "${LAB_PASS:?}"
src=$(cd "$(dirname "$0")"/upload-test && pwd)
dir=$(mktemp -d "$TMPDIR/ipsurf-upload.XXXXXXXX")
trap 'rm -rf "$dir"' EXIT
cd "$dir"
bt="$ANDROID_HOME/build-tools/37.0.0"
jar="$ANDROID_HOME/platforms/android-37.2/android.jar"
javac -source 17 -target 17 -cp "$jar" -d . "$src/UploadTest.java"
"$bt/d8" --min-api 29 --lib "$jar" app/ipsurf/uploadtest/UploadTest.class
"$bt/aapt2" link --manifest "$src/AndroidManifest.xml" -I "$jar" -o base.apk
zip -q base.apk classes.dex
"$bt/zipalign" -f 4 base.apk aligned.apk
"$bt/apksigner" sign --ks "$LAB_STORE" --ks-pass file:"$LAB_PASS" --out test.apk aligned.apk
adb install --no-incremental test.apk
trap 'adb uninstall app.ipsurf.uploadtest; rm -rf "$dir"' EXIT
adb shell am instrument -w app.ipsurf.uploadtest/.UploadTest | tee output
grep -q 'result=PASS' output
