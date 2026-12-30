#!/bin/sh
set -eu
out=build/market-benchmark/xml
mkdir -p "$out"
for f in build/market-benchmark/inputs/*.apk; do
    "$ANDROID_HOME/build-tools/37.0.0/aapt2" dump resources "$f" > "$out/dump"
    awk '/^  type / { yes=$2=="xml" } yes && /\.xml/ {gsub(/"/,""); for(i=1;i<=NF;i++) if($i ~ /\.xml$/) print $i}' \
        "$out/dump" | sort -u > "$out/$(basename "$f").txt"
    test -s "$out/$(basename "$f").txt"
done
rm "$out/dump"
