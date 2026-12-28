# Compare readers on Android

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
