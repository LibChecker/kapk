#!/bin/sh
set -eu
framework=build/XCFrameworks/release/Kapk.xcframework
if [ "${1:-}" = "--libdeflate" ]; then
    framework="kapk-libdeflate/$framework"
    set -- -D KAPK_LIBDEFLATE
    name=kapk-libdeflate
else
    name=kapk
fi
for platform in iphoneos iphonesimulator; do
    case "$platform" in
        iphoneos) suffix= ;;
        iphonesimulator) suffix=-simulator ;;
    esac
    xcrun --sdk "$platform" swiftc "$@" -parse-as-library -target "arm64-apple-ios16.0$suffix" \
        -sdk "$(xcrun --sdk "$platform" --show-sdk-path)" -F "$framework/ios-arm64$suffix" \
        -framework Kapk -Xlinker -ObjC -lz -lc++ sdk/apple/Smoke.swift -o "build/$name-$platform"
done
