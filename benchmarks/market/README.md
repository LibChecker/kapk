# Large APK benchmarks

The [timing tables](../../README.md#benchmarks) cover four standalone
APKs. [results.csv](results.csv) contains Android and desktop JVM timings
in nanoseconds, median allocation, sampled heap growth, file reads,
budget charges and inflated bytes. [Native and browser timings](portable/results.csv)
cover the overview query. The APKs stay outside version control.

## Inputs

| APK | Package | Version code | Bytes | ZIP entries | Root DEX | Classes | Native libraries | Components |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| WeChat 8.0.81 | `com.tencent.mm` | 3,240 | 296,719,379 | 19,540 | 18 | 260,318 | 220 | 2,291 |
| QQ 9.5.0 | `com.tencent.mobileqq` | 17,430 | 409,594,976 | 40,382 | 43 | 465,669 | 188 | 927 |
| Douyin 41.7.0 | `com.ss.android.ugc.aweme` | 410,701 | 362,175,341 | 45,216 | 54 | 582,695 | 239 | 1,936 |
| Bilibili 9.24.0 | `tv.danmaku.bili` | 9,240,300 | 259,371,951 | 24,625 | 39 | 394,260 | 127 | 882 |

| APK | SHA-256 |
| --- | --- |
| WeChat | `60d653e1ab015a9f7a186771fcde6f9dfaccb20ef0de7f38bc7a917d157d83db` |
| QQ | `555d184cef8a9028b871972ec8d05352e2af9c9105bac3d1d8d948330b9b63ac` |
| Douyin | `c7e386a42704b46189a7e4a583f9ac9c4dce877350bca669c63e15def116b596` |
| Bilibili | `3f2950c7efbbc58c85f32785baabdff41945b3ff5b300944e104795ca54acd8c` |

All four manifests and all 154 root DEX entries use DEFLATE. AAPT2
37.0.0 confirmed package names, version codes, version names and
component counts under `application`. Providers under `queries` are
visibility requests. They do not count as declared components.

## Method

The library was built from `b61e484`. The Pixel 9a ran Android 17 (API 37)
with a 256 MiB ART heap. The same debug test APK supplied the runner
for both passes. Its SHA-256 was
`199f35113f504f862fb84793f066c2a3c179b79ffa7b4254d3c8fdef8474eaa7`.
Android's `app_process` read each file directly from shared storage.
The Mac used local copies on an M2 Pro with 32 GiB of memory, macOS
27.3 and an OpenJDK 17.0.11 test worker with a 1 GiB heap. Both runners
hashed the inputs before timing and ran with warm file caches. Startup,
installation and transfers are outside the timing window.

The suite requires complete results. It compares every timed value
with an untimed reference, including the order of files and matches.
Java's `ZipFile` supplies independent ZIP entry counts, DEX paths,
class counts, native library paths and manifest bytes. The manifest
bytes go through the Kotlin decoder. The AAPT2 check was separate.
The report script compares file hashes and sizes, summary fields,
DEX coverage and byte counters across runtimes.

- **Identity, Basic and Full** each open and close a selective archive
  and check the full manifest entry CRC.
- **Indexed and Overview** both open a fresh archive, read Basic, count
  entries, read DEX headers, locate native libraries, inspect signing
  structures, enumerate resource locales and resolve the default label.
  The first builds a reusable index. The second calls `apk.overview()`.
  They use the same bounded ZIP header reads. The program compares the
  entire results with each other and with `Apk.overview(file)`.
- **Uncached and hit** both read Basic again on a previously queried
  archive. Only the first disables the manifest cache. Each hit consumed
  zero additional input and output bytes.
- **Markers and parallel** check for a definition of
  `androidx.startup.InitializationProvider`, the exact pool string
  `Lkotlin/Metadata;` and strings beginning with `~~D8{` or `~~R8{`.
  All root DEX files are visited. This workload raises the cumulative
  output limit from 256 to 512 MiB and retains the default 64 MiB
  per-entry buffer limit. The desktop JVM runner compares the complete
  serial and two-worker scan results. The Android runner uses serial
  reads. A pool hit alone does not establish an instruction reference.

The seven archive operations alternate direction and rotate the starting
position. Each gets 7 warmups and 31 samples. The DEX pass uses 3 warmups
and 21 samples per variant. The JVM alternates serial and parallel order.
P50 and P95 use nearest ranks. Scheduling, garbage collection and timer
overhead can affect short queries and high percentiles.

## Reads and budget charges

An untimed Okio file handle counts bytes returned to the parser, including
read-ahead. A DEX header probe reserves the compressed entry before
inflating a prefix. This explains why the overview input charge exceeds
file reads. A prefix does not establish the full CRC. These counters do
not measure physical storage traffic.

All fresh operations read the midpoint of the central directory once
on these large APKs. Repeated Basic reads avoided that range. This is
a check for repeated scans on the selected inputs. The CSV column
`worker_reads` is 1 if a thread other than the caller read file bytes.
All four JVM parallel runs recorded worker reads.

| APK | Manifest read / inflated MiB | Overview read MiB | Overview input charge MiB | Overview inflated MiB | DEX read / inflated MiB |
| --- | ---: | ---: | ---: | ---: | ---: |
| WeChat | 2.14 / 0.61 | 6.04 | 79.76 | 0.75 | 76.02 / 183.43 |
| QQ | 2.50 / 0.39 | 7.47 | 162.61 | 0.73 | 158.12 / 430.72 |
| Douyin | 4.16 / 0.73 | 9.82 | 185.88 | 1.15 | 180.80 / 454.38 |
| Bilibili | 1.77 / 0.36 | 6.67 | 131.52 | 0.67 | 127.03 / 322.77 |

## Allocation and heap growth

Each cell reports **median cumulative allocation / sampled heap growth**
in MiB. The heap sampler runs after requesting GC in a separate untimed
pass. It checks managed heap growth every 2 ms and once at completion.
It can miss short peaks and include objects awaiting collection. Neither
metric measures retained memory or process RSS.

| APK | Runtime | Identity | Basic | Full | Indexed | Overview | DEX serial | DEX parallel |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| WeChat | Pixel 9a | 5.5 / 5.6 | 5.5 / 5.6 | 11.0 / 11.1 | 17.2 / 17.4 | 10.5 / 10.5 | 25.4 / 25.6 | n/a |
| QQ | Pixel 9a | 5.2 / 5.2 | 5.2 / 5.3 | 9.1 / 9.1 | 25.9 / 26.0 | 11.9 / 12.0 | 37.6 / 37.7 | n/a |
| Douyin | Pixel 9a | 8.9 / 8.9 | 8.9 / 9.0 | 15.1 / 15.2 | 31.4 / 31.6 | 16.3 / 16.3 | 40.7 / 40.8 | n/a |
| Bilibili | Pixel 9a | 4.2 / 4.3 | 4.2 / 4.3 | 7.7 / 7.7 | 19.7 / 19.8 | 10.6 / 10.6 | 29.6 / 29.7 | n/a |
| WeChat | Mac JVM | 5.1 / 6.0 | 5.1 / 6.0 | 10.7 / 11.8 | 18.2 / 18.9 | 9.6 / 10.4 | 26.2 / 21.1 | 39.7 / 33.1 |
| QQ | Mac JVM | 4.6 / 5.0 | 4.7 / 5.0 | 8.5 / 9.0 | 28.1 / 24.5 | 10.3 / 10.7 | 39.5 / 40.8 | 54.0 / 45.1 |
| Douyin | Mac JVM | 8.0 / 9.0 | 8.0 / 9.0 | 14.4 / 15.0 | 33.8 / 34.6 | 14.4 / 14.9 | 42.2 / 29.8 | 53.9 / 35.3 |
| Bilibili | Mac JVM | 3.9 / 4.0 | 3.9 / 4.0 | 7.3 / 7.9 | 20.9 / 21.1 | 9.5 / 9.9 | 30.5 / 25.5 | 43.8 / 35.2 |

ART reports process-wide allocations in blocks. A zero median can include
small allocations. The JVM uses the test thread for archive operations
and sums live thread counters for both DEX variants so worker allocations
are included. Thread churn can add noise. Compare like operations on
the same runtime. The DEX batch projects markers and one class group.
Queries that retain many annotations or scan method bodies have different
allocation costs.

## Native and browser overviews

The [portable timing loop](portable/OverviewComparison.kt) uses only
public APIs. It opens a fresh archive for each measurement. The Kotlin/Native
debug test ran on the same M2 Pro. Kotlin JS and Wasm development tests
ran in ChromeHeadless 159. The browser loaded each verified local copy
as a Blob before timing. These results measure the parser on an existing
Blob. They exclude the time to load it and do not predict transfer time.

Both queries use bounded header reads. The loop alternates their order,
checks each complete result against the indexed reference, warms each path
four times and records 21 samples per path. The columns show P50 / P95
in milliseconds. The [portable CSV](portable/results.csv) contains 24
sets of timings in nanoseconds. Compare timings within a target. Runtime
and compilation settings differ between targets.

| Target | APK | Indexed ms | Overview ms | P50 change |
| --- | --- | ---: | ---: | ---: |
| macOS arm64 | WeChat | 110.42 / 112.79 | 69.52 / 70.66 | -37.0% |
| macOS arm64 | QQ | 183.07 / 186.79 | 95.81 / 97.12 | -47.7% |
| macOS arm64 | Douyin | 218.59 / 224.30 | 125.31 / 129.54 | -42.7% |
| macOS arm64 | Bilibili | 122.88 / 126.35 | 67.96 / 69.28 | -44.7% |
| Chrome JS | WeChat | 130.80 / 137.50 | 119.40 / 127.60 | -8.7% |
| Chrome JS | QQ | 191.70 / 216.90 | 149.70 / 165.40 | -21.9% |
| Chrome JS | Douyin | 244.40 / 271.70 | 193.10 / 212.50 | -21.0% |
| Chrome JS | Bilibili | 151.30 / 172.90 | 122.80 / 137.80 | -18.8% |
| Chrome Wasm | WeChat | 152.30 / 167.00 | 131.80 / 144.00 | -13.5% |
| Chrome Wasm | QQ | 206.00 / 220.90 | 170.10 / 184.90 | -17.4% |
| Chrome Wasm | Douyin | 259.40 / 306.20 | 228.60 / 242.00 | -11.9% |
| Chrome Wasm | Bilibili | 164.70 / 170.10 | 144.30 / 155.10 | -12.4% |

To repeat the portable comparison, include `portable/OverviewComparison.kt`
in a Kotlin test source set. Call `assess(key) { Apk.open(path) }` on
macOS or `assess(key) { Apk.open(blob) }` in a browser coroutine.
Use the first 12 characters of the sample hash as `key`. The
`PROBE times` records use variant 0 for the indexed query and variant
1 for the filtered overview.

## Comparison with the previous build

These P50 values use the same APK hashes, devices and sample counts
as the results in `90e27cb:benchmarks/market/results.csv`.
The earlier overview built a full ZIP index. The new one uses the same
fields with a filtered scan. Both DEX columns run the serial marker
query. The prior JVM allocation counter covered the test thread only.
The runs were separate, so small timing changes can reflect system load.
See the main README for the interleaved comparisons within one build.

| Runtime | APK | Overview before / after ms | P50 change | DEX before / after s | P50 change | DEX allocated before / after MiB |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| Pixel 9a | WeChat | 59.93 / 15.51 | -74.1% | 1.46 / 0.62 | -57.6% | 404.3 / 25.4 |
| Pixel 9a | QQ | 102.85 / 19.83 | -80.7% | 3.33 / 1.36 | -59.1% | 940.4 / 37.6 |
| Pixel 9a | Douyin | 129.05 / 27.17 | -78.9% | 3.64 / 1.45 | -60.2% | 996.5 / 40.7 |
| Pixel 9a | Bilibili | 73.50 / 15.84 | -78.5% | 2.73 / 0.97 | -64.5% | 704.9 / 29.6 |
| Mac JVM | WeChat | 15.02 / 8.81 | -41.4% | 1.20 / 0.64 | -46.9% | 381.1 / 26.2 |
| Mac JVM | QQ | 19.09 / 9.11 | -52.3% | 2.73 / 1.40 | -48.8% | 889.8 / 39.5 |
| Mac JVM | Douyin | 25.31 / 12.58 | -50.3% | 2.98 / 1.58 | -47.2% | 942.9 / 42.2 |
| Mac JVM | Bilibili | 14.55 / 7.82 | -46.2% | 2.01 / 1.02 | -49.2% | 665.2 / 30.5 |

## Reproduce the Android and JVM runs

Use the kapk root, a JDK 17 toolchain, Android SDK and an explicitly
selected device. Supply readable standalone APKs. Keep only the intended
local inputs in `build/market-benchmark/inputs`. The runner loads their
bytes as data. It never installs the samples. The following example uses
device paths without spaces or shell metacharacters.

```sh
export ANDROID_SERIAL="<serial>"
set -- /sdcard/Download/one.apk /sdcard/Download/two.apk
out=build/market-benchmark
mkdir -p "$out/inputs" "$out/logs"
for file in "$@"; do
    adb -s "$ANDROID_SERIAL" pull "$file" "$out/inputs/"
done
./gradlew packageAndroidDeviceTest -Pkapk.marketBenchmark=archive
adb -s "$ANDROID_SERIAL" install -r -t build/outputs/apk/androidTest/kapk-androidTest.apk
pkg=io.github.libchecker.kapk.test
apk=$(adb -s "$ANDROID_SERIAL" shell pm path "$pkg" | sed 's/^package://')
for mode in archive dex; do
    adb -s "$ANDROID_SERIAL" shell "CLASSPATH=$apk app_process /system/bin io.github.libchecker.kapk.MarketMain $mode $*" \
        > "$out/logs/android-$mode.log"
    ./gradlew jvmTest --rerun --tests '*MarketTest' "-Pkapk.marketBenchmark=$mode" \
        --console=plain > "$out/logs/jvm-$mode.log"
done
python3 benchmarks/market/report.py "$out/logs" > "$out/results.csv"
```

Use `probe` as the mode for an untimed correctness check. Compare the
`MARKET done` lines with the expected input count. Each file name on
the device must have a unique basename when downloading into one folder.
The Android runner uses the shell's file access. The samples stay out
of the test APK. The benchmark source sets are disabled by default.
