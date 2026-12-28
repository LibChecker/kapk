# Large APK benchmarks

The [timing tables](../../README.md#benchmarks) cover four standalone
APKs. [results.csv](results.csv) contains timings in nanoseconds, median
allocation, sampled heap growth, file reads, budget charges and inflated
bytes for each workload. The samples stay outside the repository.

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

The parser was built from `c22610f`. The Pixel 9a ran Android 17 (API 37)
with a 256 MiB ART heap. The same debug test APK supplied the runner for
both passes. Its SHA-256 was
`ad9d62908ed79da37ab9b18c36c2cf6f8cd3018a6f901cfb6da724332205331e`.
Android's `app_process` read the files directly from shared
storage. The Mac used local copies on an M2 Pro with 32 GiB of memory,
macOS 27.3 and an OpenJDK 17.0.11 Gradle test worker with a 1 GiB heap.
Each runner computed SHA-256 before timing. Both ran with warm file caches.
These are parser measurements. App startup, installation and downloads
are outside the timing window.

The suite requires complete results. It compares normal and counted
reads and checks each timed result against the corresponding untimed
value. Java's `ZipFile` supplies independent entry counts, DEX paths,
class counts, native library paths and manifest bytes. The latter go
through the same Kotlin manifest decoder. The AAPT2 check above was
separate. The report script also compares input hashes, summary fields,
DEX coverage and byte counters across runtimes.

- **Identity, Basic and Full** each open and close a fresh archive in
  selective mode. They include a central directory scan and one
  manifest read. All three check the manifest entry CRC.
- **Overview** opens one indexed archive, reads Basic, counts entries,
  reads DEX headers, locates native libraries, inspects signing structures,
  enumerates resource locales and resolves the default label. It reuses
  the Basic projection. A DEX header read can stop before the entry CRC.
- **Uncached and hit** read Basic again on an open, previously queried
  archive. Both reuse the ZIP index. Only the first disables the manifest
  cache. Each hit consumed zero additional input and output bytes.
- **DEX batch** opens a fresh archive and visits every root DEX. The plan
  checks for a definition of `androidx.startup.InitializationProvider`,
  the exact pool string `Lkotlin/Metadata;` and strings beginning with
  `~~D8{` or `~~R8{`. This is a table query. A pool hit alone does
  not establish a code reference. All files are decompressed one at a
  time for random access. Only this workload raises the cumulative output
  limit from 256 to 512 MiB. The per-entry buffer limit stays at 64 MiB.

The six archive operations alternate direction and rotate their starting
position. Each gets 7 warmups and 31 samples. The separate DEX pass uses
3 warmups and 21 samples. P50 and P95 use nearest ranks. Short cache hits
include timer and coroutine overhead. P95 is sensitive to GC and scheduling.

An untimed Okio file handle counts the bytes returned to the parser.
A compressed entry reserves its full input size before inflation, even
when a header probe stops early. The inflated counter includes read ahead.
None of these counters measures physical disk traffic.

| APK | Manifest query read / inflated MiB | Overview read MiB | Overview input charge MiB | Overview inflated MiB | DEX batch read / inflated MiB |
| --- | ---: | ---: | ---: | ---: | ---: |
| WeChat | 2.15 / 0.61 | 17.25 | 90.98 | 0.75 | 77.08 / 183.43 |
| QQ | 2.51 / 0.39 | 18.76 | 173.91 | 0.73 | 160.66 / 430.72 |
| Douyin | 4.17 / 0.73 | 22.50 | 198.57 | 1.15 | 183.96 / 454.38 |
| Bilibili | 1.78 / 0.36 | 14.94 | 139.78 | 0.67 | 129.26 / 322.77 |

## Allocation and heap growth

The next table gives median cumulative allocation and sampled heap
growth in MiB, shown as **allocated / heap growth**. The heap figure
comes from a separate pass. Compare the same runtime and operation.

| APK | Runtime | Identity | Basic | Full | Overview | DEX batch |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| WeChat 8.0.81 | Pixel 9a | 6.2 / 6.2 | 6.2 / 6.2 | 11.7 / 11.8 | 29.8 / 29.9 | 404.3 / 201.9 |
| QQ 9.5.0 | Pixel 9a | 5.6 / 5.6 | 5.6 / 5.7 | 9.5 / 9.5 | 38.3 / 38.4 | 940.4 / 238.9 |
| Douyin 41.7.0 | Pixel 9a | 9.7 / 9.8 | 9.7 / 9.8 | 15.9 / 16.0 | 45.6 / 45.7 | 996.5 / 232.4 |
| Bilibili 9.24.0 | Pixel 9a | 4.6 / 4.6 | 4.6 / 4.7 | 8.1 / 8.1 | 28.8 / 28.9 | 704.9 / 236.6 |
| WeChat 8.0.81 | Mac JVM | 5.6 / 7.0 | 5.6 / 7.0 | 11.2 / 12.0 | 29.8 / 15.4 | 381.1 / 205.3 |
| QQ 9.5.0 | Mac JVM | 5.0 / 6.0 | 5.0 / 5.8 | 8.8 / 9.0 | 39.6 / 26.5 | 889.8 / 222.2 |
| Douyin 41.7.0 | Mac JVM | 8.6 / 9.0 | 8.6 / 9.0 | 15.0 / 15.8 | 47.0 / 29.6 | 942.9 / 243.2 |
| Bilibili 9.24.0 | Mac JVM | 4.2 / 5.0 | 4.2 / 5.0 | 7.6 / 8.0 | 29.4 / 18.3 | 665.2 / 208.3 |

ART reports process-wide allocations in blocks. A zero median can include
small allocations. The JVM reports allocations on the test thread. The
heap sampler runs separately after requesting GC, checks managed heap use
every 2 ms and includes the final reading. It can miss short peaks and
includes objects awaiting collection. Cumulative allocation over a scan
can exceed the heap size as the runtime reclaims earlier buffers. Neither
metric measures retained memory or total process RSS.

## ZIP lookup comparison

The baseline uses `c6a82ca` with the same benchmark harness and inputs.
Both builds handle the zero-size hexadecimal attributes in Douyin.
The second build checks extra-field bounds before skipping unrelated
names and decodes ASCII paths without creating a strict decoder.
ZIP64 and Unicode path records still get their own readers. Input and
inflated byte counts agreed across builds.

P50 times below come from separate runs with the same build settings and
sample counts. They include open and close. Small differences can reflect
runtime noise. The displayed percentage uses unrounded times.

| Runtime | APK | Identity before / after ms | Change | Overview before / after ms | Change | Overview allocated before / after MiB |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| Pixel 9a | WeChat | 72.50 / 11.26 | -84.5% | 119.77 / 59.93 | -50.0% | 40.94 / 29.82 |
| Pixel 9a | QQ | 11.29 / 10.10 | -10.5% | 228.63 / 102.85 | -55.0% | 59.14 / 38.28 |
| Pixel 9a | Douyin | 163.95 / 15.74 | -90.4% | 263.63 / 129.05 | -51.0% | 69.35 / 45.61 |
| Pixel 9a | Bilibili | 8.89 / 8.03 | -9.7% | 151.18 / 73.50 | -51.4% | 42.58 / 28.81 |
| Mac JVM | WeChat | 9.41 / 8.55 | -9.2% | 16.93 / 15.02 | -11.3% | 33.71 / 29.82 |
| Mac JVM | QQ | 6.69 / 6.78 | +1.4% | 23.61 / 19.09 | -19.1% | 47.50 / 39.60 |
| Mac JVM | Douyin | 13.58 / 11.60 | -14.6% | 30.40 / 25.31 | -16.7% | 55.56 / 47.02 |
| Mac JVM | Bilibili | 6.05 / 6.11 | +1.0% | 16.89 / 14.55 | -13.8% | 34.59 / 29.37 |

WeChat and Douyin carry timestamp extras on almost every entry. QQ
and Bilibili have none. The selective lookup saved the most time on
the two archives with extras. All four had ASCII ZIP names. The JVM
identity measurements for QQ and Bilibili rose by 0.09 and 0.06 ms.
The optimization targets name decoding. It does not reduce the bytes
needed for a full DEX scan.

## Reproduce the run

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
