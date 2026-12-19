#!/usr/bin/env bash
# Exclusively for a disposable rooted AVD with a lab-signed APK and no personal data.
set -euo pipefail
: "${ANDROID_SERIAL:?}" "${LAB_STORE:?}" "${LAB_PASS:?}" "${GRADLE_USER_HOME:?}"
test "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" = 1
test "$(adb shell id -u | tr -d '\r')" = 0
test "$(adb shell getprop ro.build.type | tr -d '\r')" != user
repo=$(cd "$(dirname "$0")"/.. && pwd)
src="$repo/tools/gecko-test"
dir=$(mktemp -d "$TMPDIR/ipsurf-pref.XXXXXXXX")
trap 'rm -rf "$dir"' EXIT
cd "$dir"
bt="$ANDROID_HOME/build-tools/37.0.0"
jar="$ANDROID_HOME/platforms/android-37.2/android.jar"
aar=$(find "$GRADLE_USER_HOME/caches/modules-2" -name 'geckoview-162.0.20261214154921.aar' | head -1)
unzip -p "$aar" classes.jar > gecko.jar
javac -source 17 -target 17 -cp "$jar:gecko.jar" -d . "$src/PrefTest.java"
"$bt/d8" --min-api 29 --lib "$jar" --classpath gecko.jar app/ipsurf/prefstest/*.class
"$bt/aapt2" link --manifest "$src/AndroidManifest.xml" -I "$jar" -o base.apk
zip -q base.apk classes.dex
"$bt/zipalign" -f 4 base.apk aligned.apk
"$bt/apksigner" sign --ks "$LAB_STORE" --ks-pass file:"$LAB_PASS" --out test.apk aligned.apk
adb install --no-incremental test.apk
cleanup() {
    adb shell am force-stop app.ipsurf.android
    for table in iptables ip6tables; do
        adb shell "$table -w -D OUTPUT ! -o lo -m comment --comment ipsurf-pref-test -j DROP" || true
    done
    adb uninstall app.ipsurf.prefstest
    rm -rf "$dir"
}
trap cleanup EXIT
for table in iptables ip6tables; do
    adb shell "$table -w -I OUTPUT 1 ! -o lo -m comment --comment ipsurf-pref-test -j DROP"
done
if [ "$#" -gt 0 ]; then
    printf '%s\n' control "$@" > cases
else
    python3 - "$repo/app/src/main/assets/gecko.json" > cases <<'PY'
import json,sys
data=json.load(open(sys.argv[1]))
for name in ['control', *data['env'], 'TZ', *data['prefs'], 'network.proxy.http_port', 'network.proxy.ssl_port']:
    print(name)
PY
fi
adb shell 'sha256sum $(pm path app.ipsurf.android | head -1 | cut -d: -f2)' | cut -d' ' -f1
while read -r omit; do
    [[ "$omit" =~ ^[a-zA-Z0-9._-]+$ ]]
    adb shell am force-stop app.ipsurf.android </dev/null
    adb shell am instrument -w -e omit "$omit" app.ipsurf.prefstest/.PrefTest </dev/null > sample
    grep '^INSTRUMENTATION_RESULT:' sample || { head -4 sample; exit 1; }
    grep -q '^INSTRUMENTATION_CODE: -1' sample || exit 1
    if [ "$omit" = control ]; then
        grep -q 'sample=Asia/Tashkent secure=true .*proxy=true' sample || exit 1
    fi
done < cases
