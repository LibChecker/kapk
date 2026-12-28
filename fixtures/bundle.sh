#!/bin/sh
# Requires bundletool 1.18.3 on PATH or a BUNDLETOOL executable.
set -eu
bundletool="${BUNDLETOOL:-bundletool}"
aapt2="$ANDROID_HOME/build-tools/37.0.0/aapt2"
out=build/fixtures
"$aapt2" link --proto-format -I "$ANDROID_HOME/platforms/android-36/android.jar" \
    --manifest fixtures/AndroidManifest.xml -o "$out/proto.zip" "$out/compiled.zip"
python3 - <<'PY'
from zipfile import ZipFile
from pathlib import Path
out = Path("build/fixtures")
with ZipFile(out / "proto.zip") as src, ZipFile(out / "module.zip", "w") as dest:
    for path in src.namelist():
        name = "manifest/" + path if path == "AndroidManifest.xml" else path
        dest.writestr(name, src.read(path))
    dest.write(out / "classes.dex", "dex/classes.dex")
    dest.write(out / "armv7a.so", "lib/armeabi-v7a/libexample.so")
    dest.write(out / "aarch64.so", "lib/arm64-v8a/libexample.so")
PY
"$bundletool" build-bundle --modules="$out/module.zip" --output="$out/test.aab" --overwrite
"$bundletool" build-apks --bundle="$out/test.aab" --output="$out/test.apks" --aapt2="$aapt2" --overwrite
echo '{"supportedAbis":["arm64-v8a","armeabi-v7a"],"supportedLocales":["fr-CA"],"screenDensity":420,"sdkVersion":35}' > "$out/device.json"
"$bundletool" extract-apks --apks="$out/test.apks" --device-spec="$out/device.json" --output-dir="$out/extracted"
