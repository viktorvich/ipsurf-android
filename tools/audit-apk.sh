#!/usr/bin/env bash
# Scan all classes*.dex in the actual installable file. Include literals as well as invoke sites.
set -euo pipefail
apk=$1
bt="$ANDROID_HOME/build-tools/37.0.0"
work=$(mktemp -d "$TMPDIR/ipsurf-audit.XXXXXXXX")
trap 'rm -rf "$work"' EXIT
shasum -a 256 "$apk"
"$bt/apksigner" verify "$apk"
"$bt/aapt" dump badging "$apk" | grep -E '^package:|^sdkVersion:|^targetSdkVersion:|^application-debuggable|^native-code:'
"$bt/aapt" dump permissions "$apk" | tee "$work/permissions"
diff -u <(printf '%s\n' android.permission.ACCESS_NETWORK_STATE android.permission.CAMERA android.permission.INTERNET \
    android.permission.REQUEST_INSTALL_PACKAGES app.ipsurf.android.permission.UPDATE_STATUS) \
  <(sed -n "s/^uses-permission[^:]*: name='\([^']*\)'.*/\1/p" "$work/permissions" | sort -u)
# The installer result must still be restricted to the same signing identity.
"$bt/aapt" dump xmltree "$apk" AndroidManifest.xml | awk '
    /E: / { own = signature = 0 }
    /E: permission / { permission = 1; next }
    /E: / { permission = 0 }
    /android:name.*="app[.]ipsurf[.]android[.]permission[.]UPDATE_STATUS"/ && permission { own = 1 }
    /android:protectionLevel/ && permission && /\)0x2$/ { signature = 1 }
    own && signature { matched++; own = 0 }
    END { if (matched != 1) exit 1 }'
unzip -q "$apk" 'classes*.dex' -d "$work"
for file in "$work"/classes*.dex; do
  echo "dexdump -d $(basename "$file")"
  "$bt/dexdump" -d "$file" | LC_ALL=C awk -v F="$(basename "$file")" '
    /\(in L[^)]*\)/ {m=$0; sub(/.*\(in /,"",m); sub(/\).*/,"",m); cls=m}
    /^ *name *: / {n=$0; sub(/.*: /,"",n); meth=n}
    /invoke-.*Landroid\/telephony\/(TelephonyManager|SubscriptionManager|SubscriptionInfo);\.|invoke-.*(AdvertisingId|AppSetId|Firebase|SafetyNet|IntegrityManager)|const-string.*"(android_id|ANDROID_ID|com.google.android.gms.permission.AD_ID)"/ {
      print F, cls, meth, "->", $0
    }
    /invoke-.*Landroid\/provider\/Settings\$Secure;\.get/ {print F, cls, meth, "-> Settings.Secure", $0 > "/dev/stderr"}
    /Class descriptor.*Lcom\/google\/(android\/gms|firebase)\// {print F, $0}
    /Class descriptor/ {nclasses++}
    END {if(nclasses<1)exit 2; print F, nclasses, "classes" > "/dev/stderr"}' >> "$work/matches"
done
sort -u "$work/matches"
echo "telephony, Android ID, advertising/integrity and SDK matches: $(wc -l < "$work/matches")"
test ! -s "$work/matches"
