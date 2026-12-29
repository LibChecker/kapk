#!/bin/bash
# Install only this sample. Refuse to replace a package left on the device.
set -eu
cd "$(dirname "$0")/../.."
: "${ANDROID_SERIAL:?Select an Android device}"
device() { adb -s "$ANDROID_SERIAL" "$@"; }

for kind in plain accelerated; do
    if device shell pm path "dev.kapk.probe.$kind" | grep -q '^package:'; then
        echo "dev.kapk.probe.$kind already installed" >&2
        exit 1
    fi
done

probe() {
    local kind=$1 variant=$2 enabled=$3 expected=$4
    local pkg="dev.kapk.probe.$kind"
    local apk="samples/accelerator/build/outputs/apk/$kind/$variant/accelerator-check-$kind-$variant.apk"
    device install -t "$apk"
    local output
    output=$(device shell am instrument -w -e enabled "$enabled" "$pkg/dev.kapk.probe.Probe")
    echo "$kind $variant: $output"
    device uninstall "$pkg"
    grep -q 'INSTRUMENTATION_CODE: -1' <<< "$output"
    grep -q "verified=decoded=$expected" <<< "$output"
}
./gradlew -p samples/accelerator assembleDebug assembleRelease "$@"
for variant in debug release; do
    probe plain "$variant" false 0
    probe accelerated "$variant" true 2
done
./gradlew -p samples/accelerator assembleAcceleratedRelease -PomitNative "$@"
probe accelerated release false 0
