#!/usr/bin/env bash
# Always resolve Maven metadata, never include source or use friend paths.
set -eu
version=$1
args=("-PkapkVersion=$version" --no-configuration-cache --max-workers=3)
if [[ $# == 2 ]]; then
    args+=("-Dmaven.repo.local=$2" -PkapkLocalCheck)
else
    # Ensure the published artifacts, not outputs of the local consumer run, are checked.
    args+=(--refresh-dependencies)
fi

targets=(jvmTest compileAndroidMain compileKotlinMacosArm64 compileKotlinIosArm64
    compileKotlinIosSimulatorArm64 compileKotlinLinuxArm64 compileKotlinLinuxX64
    compileKotlinMingwX64 compileKotlinJs compileKotlinWasmJs)
./gradlew -p samples/consumer "${args[@]}" "${targets[@]}" --rerun-tasks
./gradlew -p samples/consumer "${args[@]}" -PkapkAccelerated "${targets[@]}" macosArm64Test --rerun-tasks
./gradlew -p samples/accelerator "${args[@]}" assemblePlainRelease assembleAcceleratedRelease
