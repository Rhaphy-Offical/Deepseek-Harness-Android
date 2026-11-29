#!/system/bin/sh
# On-device APK toolchain driver (research prototype; called by JS/TS/Python/Kotlin layer).
# Usage: sh build.sh <src_dir> <out_apk> [package] [activity] [label]
# Example:
#   sh build.sh /sdcard/aaaaa/gen-src /sdcard/aaaaa/gen.apk com.dsh.gen MainActivity GenApp
set -e

ROOT=$(cd "$(dirname "$0")" && pwd)
DV=${DALVIKVM:-/apex/com.android.art/bin/dalvikvm}
[ -x "$DV" ] || DV=/system/bin/dalvikvm

SRC=$1
OUT=$2
PKG=${3:-com.dsh.gen}
ACT=${4:-MainActivity}
LABEL=${5:-GenApp}
WORK=${WORK:-/data/local/tmp/apkbuild-work}

[ -n "$SRC" ] && [ -n "$OUT" ] || { echo "usage: build.sh <src_dir> <out_apk> [package] [activity] [label]" >&2; exit 2; }

# The caller only names the output file; create its parent so a fresh path works.
mkdir -p "$(dirname "$OUT")"

rm -rf "$WORK"
mkdir -p "$WORK/classes" "$WORK/dex"

# 1) Java source -> binary AndroidManifest.xml is produced later by aapt2 link.
cat > "$WORK/AndroidManifest.xml" <<EOF
<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="http://schemas.android.com/apk/res/android"
    package="$PKG" android:versionCode="1" android:versionName="1.0">
  <uses-sdk android:minSdkVersion="24" android:targetSdkVersion="35" />
  <application android:label="$LABEL" android:allowBackup="false">
    <activity android:name=".$ACT" android:exported="true">
      <intent-filter>
        <action android:name="android.intent.action.MAIN" />
        <category android:name="android.intent.category.LAUNCHER" />
      </intent-filter>
    </activity>
  </application>
</manifest>
EOF

# 2) Java -> .class (ECJ, pre-dexed jar, no JVM needed)
SRCS=$(find "$SRC" -name '*.java')
[ -n "$SRCS" ] || { echo "no .java files in $SRC" >&2; exit 3; }
"$DV" -cp "$ROOT/ecj.jar" org.eclipse.jdt.internal.compiler.batch.Main \
  -proc:none -classpath "$ROOT/android.jar" -source 8 -target 8 \
  -d "$WORK/classes" $SRCS

# 3) .class -> classes.dex (D8, converted to dex, no JVM needed)
CLS=$(find "$WORK/classes" -name '*.class')
"$DV" -cp "$ROOT/d8.dex:$ROOT/d8_classes2.dex" com.android.tools.r8.D8 \
  --min-api 24 --output "$WORK/dex" $CLS

# 4) manifest/resources -> unsigned APK (native aapt2 + bundled Termux libs)
# Android assets do not preserve the executable bit; restore it after extraction.
chmod 755 "$ROOT/bin/aapt2"
LD_LIBRARY_PATH="$ROOT/lib" "$ROOT/bin/aapt2" link \
  -o "$WORK/unsigned.apk" -I "$ROOT/framework-res.apk" \
  --manifest "$WORK/AndroidManifest.xml" \
  --min-sdk-version 24 --target-sdk-version 35 \
  --version-code 1 --version-name 1.0

# 5) insert classes.dex into APK (tiny ZipAdd dex; resources.arsc kept STORED)
"$DV" -cp "$ROOT/zipadd.dex" ZipAdd \
  "$WORK/unsigned.apk" "$WORK/dex/classes.dex" "$WORK/withdex.apk"

# 6) sign v2/v3 (apksigner converted to dex)
"$DV" -cp "$ROOT/apksigner.dex" com.android.apksigner.ApkSignerTool sign \
  --ks-type PKCS12 --ks "$ROOT/debug.p12" --ks-key-alias androiddebugkey \
  --ks-pass pass:android --key-pass pass:android \
  --min-sdk-version 24 --v1-signing-enabled true --v2-signing-enabled true \
  --out "$OUT" "$WORK/withdex.apk"

echo "BUILT: $OUT"
