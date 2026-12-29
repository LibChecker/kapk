#!/usr/bin/env bash
# Run on a dedicated arm64 device. The sample APKs are only read as data.
set -eu
cd "$(dirname "$0")/../.."
: "${ANDROID_SERIAL:?Select the test device}"
device() { adb -s "$ANDROID_SERIAL" "$@"; }
test "$(device shell getprop ro.product.cpu.abi)" = arm64-v8a
mkdir -p build
logs=$(mktemp -d "$PWD/build/libdeflate-XXXXXXXX")
echo "Logs: $logs"
./gradlew -p samples/accelerator assembleAcceleratedRelease -Pbenchmark "$@"
apk=samples/accelerator/build/outputs/apk/accelerated/release/accelerator-check-accelerated-release.apk
unzip -p "$apk" lib/arm64-v8a/libkapk_deflate.so > "$logs/libkapk_deflate.so"
test -s "$logs/libkapk_deflate.so"
dir=$(device shell mktemp -d /data/local/tmp/kapk-perf.XXXXXXXX)
[[ $dir =~ ^/data/local/tmp/kapk-perf\.[a-zA-Z0-9]+$ ]]
cleanup() {
    device shell "cd $dir && rm -f runner.apk libkapk_deflate.so 0.apk 1.apk 2.apk 3.apk" || :
    device shell "rmdir $dir" || :
}
trap cleanup EXIT
device push "$apk" "$dir/runner.apk"
device push "$logs/libkapk_deflate.so" "$dir/"
device shell "chmod 444 $dir/runner.apk; chmod 555 $dir/libkapk_deflate.so"
i=0
for name in QQ-9.5.0.apk 哔哩哔哩-9.24.0.apk 微信-8.0.81.apk 抖音-41.7.0.apk; do
    device push "build/market-benchmark/inputs/$name" "$dir/$i.apk"
    i=$((i+1))
done
device shell "cd $dir && sha256sum [0-3].apk" > "$logs/inputs.sha256"
while read -r hash name; do
    grep -Fq "$hash" benchmarks/market/README.md
done < "$logs/inputs.sha256"
run() {
    local label=$1 i=$2 query=$3 order=$4 n=$5
    echo "$label"
    device shell "dumpsys thermalservice | grep 'Thermal Status'
        CLASSPATH=$dir/runner.apk app_process -Djava.library.path=/system/lib64:/system_ext/lib64:$dir /system/bin dev.kapk.probe.Benchmark $dir/$i.apk $query $order $n
        rc=\$?
        dumpsys thermalservice | grep 'Thermal Status'
        exit \$rc" > "$logs/$label.log"
    grep -q '^DONE' "$logs/$label.log"
}
for pair in 0-mixed 1-markers 3-mixed 2-markers 1-mixed 0-markers 2-mixed 3-markers; do
    for ((j=0;j<12;j++)); do
        heat=$(device shell dumpsys thermalservice | awk '/Thermal Status:/{print $3;exit}')
        if test "$heat" = 0; then break; fi
        sleep 5
    done
    run "$pair" "${pair%-*}" "${pair#*-}" AB 15
done
for i in 0 1 2 3; do
    run "$i-verify" "$i" markers verify false
    for query in markers mixed; do
        for enabled in false true; do
            run "$i-$query-$enabled" "$i" "$query" memory "$enabled"
        done
    done
    run "$i-cancel" "$i" cancel AB 25
done
# Keep this independent, reverse-order repeat separate from the first run.
for ((j=0;j<40;j++)); do
    heat=$(device shell dumpsys thermalservice | awk '/Thermal Status:/{print $3;exit}')
    if test "$heat" = 0; then break; fi
    sleep 5
done
run 1-mixed-repeat 1 mixed BA 21
