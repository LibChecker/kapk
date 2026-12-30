# Parser benchmarks

See [large APK benchmarks](market/README.md) for the Pixel 9a and desktop
JVM runs, input hashes, byte counters and reproducible commands.

The [paired comparisons](market/comparisons.md) cover the DEX projection
and browser range changes on the same inputs.

## Compare readers on Android

Use a separate verification checkout of kapk with a JDK 17 toolchain, a
connected Android device and a local LibChecker checkout. The comparison
uses the original LibChecker readers at a specified Git commit. It stages
only the required files under the ignored build directory. Local edits in
the LibChecker checkout do not affect the comparison.

Run the following from the kapk root. Set `LC_ROOT` to the checkout,
`LC_REF` to a commit, and `serial` to the selected device. The preparation
script looks in the Gradle cache for the axml 1.1.8 AAR. Set `AXML_AAR`
to supply it directly.

```sh
ref=$(python3 benchmarks/prepare.py "$LC_ROOT" "$LC_REF")
ANDROID_SERIAL="$serial" ./gradlew connectedAndroidDeviceTest \
  -Pkapk.compare="$ref" \
  -Pandroid.testInstrumentationRunnerArguments.class=io.github.libchecker.kapk.ReaderComparison
grep KapkCompare build/outputs/androidTest-results/connected/*/*/*ReaderComparison*.txt
```

The test compares manifest declarations, static library dependencies,
permission SDK limits, component flags and icons, ZIP entry order, signing scheme
indicators, and resource locales. It measures identity queries on the
instrumentation APK and an archive with 4,097 entries. Each round alternates
the order of the two readers. After 15 warmups it records 61 observations
per reader. Open timings include file open and close with a warm OS cache.
Reuse timings include the existing ZIP handle on the reference side and
the completed identity cache on the kapk side.

ART allocation counters and sampled heap sizes cover the process. The
high-water mark includes both readers and the test runner. Use the same
device and inputs for comparisons. The test uses debug instrumentation.
Production R8 timings may differ.

## Estimate the Android code size

```sh
./gradlew assembleAndroidMain
python3 benchmarks/r8_size.py
```

The script runs the Android Gradle plugin's R8 in release mode on two small
consumers with the same Kotlin, Okio, and coroutine dependencies. The second
opens a local APK and queries its basic manifest. Compare raw DEX and zlib
level 9 sizes. These deltas estimate the cost for this call graph. Measure
the consuming app separately before removing its existing dependencies.

## DEX measurements

Freeze a single input before enabling the benchmark source set. Use a
locally built test APK with at least one DEX. Keep the same copy for all
comparisons. The staged file is embedded only in opt-in test builds.

```sh
./gradlew packageAndroidDeviceTest
mkdir -p build/dex-benchmark/resources
cp build/outputs/apk/androidTest/kapk-androidTest.apk build/dex-benchmark/resources/kapk-input.bin
ANDROID_SERIAL="$serial" ./gradlew connectedAndroidDeviceTest -Pkapk.dexBenchmark \
  -Pandroid.testInstrumentationRunnerArguments.class=io.github.libchecker.kapk.InstructionComparison
grep KapkDex build/outputs/androidTest-results/connected/*/*/*InstructionComparison*.txt
./gradlew assembleAndroidMain
python3 benchmarks/r8_size.py --dex
```

The reference test compares the complete ordered sequence of caller ID,
code-unit position, opcode, reference ID, and secondary prototype for string
and method operands in the largest DEX by class count. The timing loops use
fresh views over the same decompressed bytes. Both readers must finish and
produce the same digest. ZIP input and inflation are reported separately.
Allocation deltas use the process-wide ART counter. Heap growth is the
largest sampled increase during an additional untimed query after GC,
with a 2 ms sample interval. It can miss brief peaks.

The R8 DEX profiles add an annotation and prefix reader to the manifest
consumer, then add either the full instruction visitor or the ID visitor.
Compare rows from the same script invocation. No test APK or reference
parser is included in these release measurements.

### Query and index experiments

For the full matrix use the same frozen APK across runs. The reference
workload uses `classes7.dex` for one file, adds `classes9.dex` for the
two-file case, and tests the original APK as a whole. To reproduce it,
build the instrumentation APK from the annotation stage (before the
instruction visitors) separately and preserve that file. Verify the
logged SHA-256 before comparing reports. To use another input, adapt
the two sample paths to files containing annotations and code references.

```sh
./gradlew packageAndroidDeviceTest assembleAndroidMain -Pkapk.dexBenchmark
adb -s "$serial" install -r -t build/outputs/apk/androidTest/kapk-androidTest.apk
pkg=io.github.libchecker.kapk
adb -s "$serial" shell am instrument -w \
  -e class "$pkg.InstructionComparison,$pkg.QueryComparison,$pkg.IndexComparison,$pkg.ArchiveComparison,$pkg.PageComparison" \
  "$pkg.test/androidx.test.runner.AndroidJUnitRunner" > build/dex-benchmark/measurements.txt
grep -E 'KapkDex|OK [(]' build/dex-benchmark/measurements.txt
python3 benchmarks/r8_size.py --dex --scan
```

Check the test count and both rows of every pair. Prefer the instrumentation
stream for measurements because logcat can drop lines. The benchmark code
and frozen file are excluded when `kapk.dexBenchmark` is absent.

- `QueryComparison` chooses the first and last distinct string operands
  in traversal order and a string absent from the pool. It compares
  the first actual use against typed instruction traversal.
- `ArchiveComparison` compares six independent projections with one batch.
  The same projection set covers class hits, method signatures, missing
  methods, class annotations, and build marker prefixes. It verifies the
  complete values and file origins before timing. Opening uses a fresh
  archive for each sample. Reuse keeps the ZIP index and page cache alive.
  Logged input counts include prefetch. Each full inflation charges the
  compressed bytes once. The class enumeration check compares every
  descriptor by logical file and original ordinal before timing.
- `IndexComparison` includes index construction in the repeated-query
  rows. Only the warm row starts with a previously built index. The
  reported array size excludes runtime object headers.
- `PageComparison` compares ordinary paged reads with four pinned
  read-only windows over the same stored entry.

Treat these as paired debug measurements on a fixed corpus. The break-even
point depends on the file, query selectivity, and order. The R8 profiles
measure release DEX size for different consumer call graphs, separately
from device timing.

## Public API comparison

Use the frozen input from [DEX measurements](#dex-measurements) with
`classes7.dex`. Build the opt-in test APK and run only `ApiComparison`.

```sh
./gradlew packageAndroidDeviceTest -Pkapk.dexBenchmark
adb -s "$serial" install -r -t build/outputs/apk/androidTest/kapk-androidTest.apk
pkg=io.github.libchecker.kapk
adb -s "$serial" shell am instrument -w -e class "$pkg.ApiComparison" \
  "$pkg.test/androidx.test.runner.AndroidJUnitRunner"
```

The Pixel 9a run used `141c168` and a frozen APK with 32 entries and 11 DEX files.
Its SHA-256 was `42611e14c399781209de1c76a36f0a241e50f9f63d2af60bd0c02509f9c778cf`.
A new test APK can differ. Keep the hash with the results.

| Operation | Variant | Warmups | Samples | P50 ms | P95 ms | Median allocated bytes | Sampled heap growth in bytes |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Full, Basic, Identity | Cache off | 20 | 101 | 1.932 | 5.784 | 65,536 | 196,608 |
| Full, Basic, Identity | Cache hit | 20 | 101 | 0.055 | 0.125 | 0 | 98,304 |
| Eight name lookups | Selective | 10 | 61 | 0.653 | 0.848 | 0 | 131,072 |
| Eight name lookups | Indexed | 10 | 61 | 0.082 | 0.160 | 0 | 98,304 |
| Read one DEX | Buffer | 9 | 41 | 2.171 | 2.521 | 462,848 | 593,920 |
| Read one DEX | Stream | 9 | 41 | 4.015 | 5.280 | 434,176 | 565,248 |
| Batch scan | Reuse plan | 9 | 41 | 12.869 | 16.225 | 1,146,880 | 1,245,184 |
| Batch scan | Build DSL each time | 9 | 41 | 13.200 | 15.861 | 1,146,880 | 1,245,184 |

The test checks values and completeness before alternating each pair.
The first three pairs reuse open archives. Each uncached manifest sequence
read 2,283 compressed bytes and inflated 6,588 bytes. A cache hit needed
zero additional bytes. Both entry reads checked the same 390,092 bytes
and CRC. The scan opens a fresh view on the same decompressed DEX for
each run. Both plans visited 1,305 methods and 30,131 instructions.

The ART allocation counter advances in blocks, so a median of zero can
include small allocations. An untimed pass samples managed heap growth
every 2 ms. Short operations can finish between samples. The two DSL paths
had the same median allocation. The direct buffer read had lower median
latency on this compressed entry. Streaming saved about
6% in median allocation and can process entries above the buffer limit.

### R8 size for the same consumer

Run `python3 benchmarks/r8_size.py --dex --scan --overview --min-api 26` after
`:assembleAndroidMain`. R8 9.5.29 targeted API 26 in release mode. These
figures compare the core AAR in 0.2.2 (`0020cd8`) and 0.2.3, using identical
Java entry points. Values are bytes for the whole sample consumer.

| Reachable code | Prior raw DEX | Current raw DEX | Prior zlib-9 | Current zlib-9 | Compressed change |
| --- | ---: | ---: | ---: | ---: | ---: |
| Dependencies only | 52,944 | 52,944 | 28,481 | 28,481 | 0 |
| Basic manifest | 203,536 | 206,260 | 108,568 | 109,828 | +1,260 |
| DEX view | 249,648 | 252,324 | 133,376 | 134,805 | +1,429 |
| Typed instructions | 274,948 | 277,920 | 147,389 | 148,919 | +1,530 |
| Reference IDs | 267,792 | 270,632 | 144,204 | 145,764 | +1,560 |
| Batch scan | 303,308 | 306,208 | 163,286 | 164,787 | +1,501 |
| Batch with caller index | 310,784 | 313,668 | 167,805 | 169,281 | +1,476 |
| Class stream | 293,200 | 294,692 | 158,592 | 159,337 | +745 |
| APK overview | 271,844 | 273,692 | 146,455 | 147,433 | +978 |

The batch scan grew by 2,900 raw DEX bytes, above the 2 KiB target. All
compressed deltas were below 2 KiB. The basic reader adds 81,347 compressed
bytes over dependencies alone and the overview adds 118,952 bytes.

The [Android consumer](../samples/accelerator) also measures the incremental
cost of adding `kapk-libdeflate` to the 0.2.3 core. Build both release
flavors without `-Pbenchmark`. The signed universal APK grew from 118,647
to 229,545 bytes, including ZIP alignment and signing. Its DEX grew from
195,108 to 197,472 bytes. The native payload was 15,448 bytes for arm64-v8a,
14,740 for armeabi-v7a, 29,268 for x86 and 28,176 for x86_64. A split
delivery can include only the matching ABI. The core AAR contains no JNI
libraries.

```sh
./gradlew -p samples/accelerator assemblePlainRelease assembleAcceleratedRelease
ANDROID_SERIAL="<serial>" samples/accelerator/check.sh
```

The probe verifies automatic activation in debug and R8 release builds.
It also builds a release with the JNI library deliberately excluded to
check fallback. Rebuild the standard release before measuring size.
