#!/bin/sh
# The Gradle wrapper cross-links both Linux targets. Mount only the test executable.
set -eu
root="$PWD"
if [ "${1:-}" = "--libdeflate" ]; then
    root="$root/kapk-libdeflate"
fi
for pair in linuxArm64:arm64 linuxX64:amd64; do
    target=${pair%:*}
    arch=${pair#*:}
    binary="$root/build/bin/$target/debugTest/test.kexe"
    test -f "$binary"
    echo "Running $target"
    docker run --rm --platform "linux/$arch" --network none --read-only \
        --tmpfs /tmp:rw,noexec,nosuid,size=128m -v "$binary:/kapk-test:ro" \
        debian:bookworm-slim /kapk-test
done
