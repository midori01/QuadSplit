#!/usr/bin/env bash
# Builds dist/QuadSplit-<version>.apk with native SDK tools. KEYSTORE selects the signing key.
set -euo pipefail
cd "$(dirname "$0")"
sdk="${ANDROID_HOME:-$HOME/android-sdk}/platforms/android-37.0/android.jar"
version="$(sed -n 's/.*versionName="\([^"]*\)".*/\1/p' AndroidManifest.xml)"
work=build/work
key="${KEYSTORE:-build/debug.keystore}"
rm -rf "$work"
mkdir -p "$work"/{classes,stubs,dex,gen} dist
aapt2 compile --dir res -o "$work/res.zip"
aapt2 link --manifest AndroidManifest.xml -I "$sdk" --java "$work/gen" -o "$work/unaligned.apk" "$work/res.zip"
javac --release 17 -cp "$sdk" -d "$work/stubs" $(find stubs -name '*.java')
javac --release 17 -Xlint:all,-options,-classfile -cp "$work/stubs:libs/libxposed-api-102.jar:$sdk" -d "$work/classes" \
    $(find src "$work/gen" -name '*.java')
d8 --release --min-api 35 --lib "$sdk" --classpath "$work/stubs" --classpath libs/libxposed-api-102.jar \
    --output "$work/dex" $(find "$work/classes" -name '*.class')
zip -qj "$work/unaligned.apk" "$work/dex/classes.dex"
zip -q "$work/unaligned.apk" META-INF/xposed/{module.prop,java_init.list,scope.list}
zipalign -f 4 "$work/unaligned.apk" "$work/aligned.apk"
[[ -f "$key" ]] || keytool -genkeypair -keystore "$key" -alias debug -storepass android -keypass android \
    -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=QuadSplit" >/dev/null 2>&1
apksigner sign --ks "$key" --ks-pass pass:android --out "dist/QuadSplit-$version.apk" "$work/aligned.apk"
rm -f "dist/QuadSplit-$version.apk.idsig"
echo "Built dist/QuadSplit-$version.apk"
