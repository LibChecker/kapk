# Compiled XML and ELF comparison

This run used the working tree based on kapk `cbdcf06`, the read-only
LibChecker parser at `46c056608`, and the four [hashed APKs](../README.md#inputs).
The [raw summary](results.csv) includes P50 and nearest-rank P95 wall
time, median calling-thread CPU time, allocation, archive reads, inflated
output and explicit staging writes. The JVM ran on Apple Silicon with
OpenJDK 17.0.11 and a 1 GiB heap. Android used a Pixel 9a running Android
17 (API 37), ART and a 256 MiB heap. Neither run used libdeflate.

## Prefix and evidence comparison

The [prefix measurements](prefix.csv) use the four hashed APKs above,
a working tree based on `b7a9ab1`, JDK 25 on Apple Silicon and a USB Pixel
9a on Android 17. Both use the platform inflater. The baseline reads
DEFLATE entries with `apk.openInputStream(entry)` and the Java
`ElfParser` from LibChecker `46c056608`. Stored layouts use kapk on both
sides. The second value in each cell uses `elfLayoutEvidence` directly.
The CSV also includes strict `elfLayout` and a reconstruction of the old
channel path using the same strict parser. The latter isolates delivery
costs and does not represent a separately installed release.

| Fresh archive | Pixel P50 ms | Pixel P95 ms | Pixel CPU ms | Pixel allocated MB | JVM P50 ms | Output bytes |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| WeChat | 26.7 → 15.5 | 42.1 → 47.0 | 26.2 → 15.4 | 24.2 → 9.8 | 12.4 → 7.3 | 1,659,904 → 210,944 |
| QQ | 101.0 → 21.6 | 119.3 → 29.9 | 100.7 → 21.5 | 35.4 → 13.2 | 46.8 → 8.7 | 1,546,736 → 195,584 |
| Douyin | 37.8 → 26.4 | 61.7 → 43.1 | 37.1 → 25.6 | 33.3 → 16.5 | 14.8 → 8.2 | 1,943,288 → 244,736 |
| Bilibili | 21.5 → 15.2 | 132.6 → 85.9 | 21.3 → 15.1 | 18.0 → 9.1 | 9.1 → 5.2 | 1,019,196 → 129,728 |
| Synthetic | 7.4 → 5.1 | 9.0 → 6.6 | 7.0 → 5.1 | See below | 2.0 → 1.3 | 373,800 → 188,120 |

Each group rotates four modes over five warmups and twelve measured
rounds. Nearest-rank P95 is the maximum. WeChat's Pixel tail increased.
File caches were warm. Fresh runs include opening, selecting entries and
closing. Reused runs hold the selection and open archive, with zero
directory midpoint reads. Read bytes come from a forwarding file system,
including local ZIP headers. The budget still reserves each compressed
range. CPU and JVM allocations cover the calling thread. ART process
allocation counters sometimes returned zero deltas, especially for
short synthetic rounds. Treat these as missing observations even where
the raw median is zero. Peak Pixel VmHWM across processes was 379,400 KiB.
A separate 1 GiB JVM run peaked at 606,650,368 bytes RSS.
Peak measurements include all modes, detail checks and runtime overhead.
These scans do not measure the installed-app workload or UI latency.

The direct pull path removes a producer and two channels per entry on
buffered local sources. Reducing input blocks from 64 to 4 KiB and output
blocks from 8 to 1 KiB avoids inflating most of the first 8 KiB for
small program tables. Both strict paths matched on 759 layouts and
18 failures. Evidence and the reference matched on 761 layouts and
16 non-ELF failures in directory order, including the two damaged QQ
files. The declaration of 65,536 in `libuvjni.so` is unverified.
`libMiniAppCore.so` supplies only type 3. Those results are partial.

A separate check compared ordered dependency names, first-table defined
global JNI functions with duplicates, and static table presence. All
759 successful results matched, including `libwechatnormsg.so` with a
partial symbol result for index 23 at offset 3,600. The remaining 18
failed on both sides with different categories (Java I/O and malformed
input). The benchmark does not reinterpret those errors as empty lists.

The synthetic APK repeats six cases twenty times. They cover ELF32,
ELF64, a table starting at byte 4,083, missing `DT_STRSZ`, a truncated
program table and a corrupt version and header size with intact offsets.
The last case intentionally drops the Java reader's alignment because
the offsets cannot be trusted. All other normalized layouts match.
The bounded dependency recovery for missing `DT_STRSZ` matched Java.

To repeat, build the reference JAR as described under Reproduce using
the pinned checkout, then run the following commands. On Android use
the same temporary directory setup below with `MigrationMain prefix "$apk"`
instead of the XML directory argument, once per input.

```sh
./gradlew :packageAndroidDeviceTest :jvmTest --tests '*PrefixTest' \
  -Pkapk.marketBenchmark=migration --console=plain > build/prefix-jvm.log
python3 benchmarks/market/elf/prefix_report.py build/prefix-jvm.log build/prefix-android.log
```

The API 24 R8 9.5.29 batch and overview consumers stayed at 306,540
and 274,404 DEX bytes. The class stream consumer grew from 295,028 to
295,036 bytes (159,537 to 159,554 with zlib-9). None calls ELF directly.
The core AAR grew from 1,282,012 to 1,302,179 bytes.

### Selected platform streams

Run `./gradlew :jvmTest --tests '*StreamComparisonTest' -Pkapk.marketBenchmark=migration`
with the same comparison JAR and local APKs. This separate correctness
check supplies independently opened JDK ZIP streams for the same selected
record to each reader, including stored entries. It compares type, minimum
declared alignment, dependencies, ordered exports and static table state.
All 777 matched after normalizing failures. The 16 layout failures and 18
detail failures remained failures. No temporary files remained after each
APK. The timing table above measures the archive API only.

## Optimized detail query

The [paired detail results](paired.csv) compare two unpublished builds
based on the same commit. The first used the original scoped ELF
implementation. The second reuses private inflate blocks during staging,
reuses cursors for symbol and name reads and applies the caller's
`namePrefixes()` before creating objects for short ASCII names.
The original [comparison with LibChecker](results.csv) below predates
these optimizations.

| APK | Pixel P50 ms | Pixel allocation MB | JVM P50 ms | JVM allocation MB |
| --- | ---: | ---: | ---: | ---: |
| WeChat | 3111 → 1794 | 582 → 118 | 1947 → 1754 | 495 → 115 |
| QQ | 2047 → 1078 | 513 → 128 | 1430 → 1301 | 426 → 126 |
| Douyin | 2464 → 1454 | 447 → 127 | 1387 → 1267 | 383 → 119 |
| Bilibili | 1074 → 674 | 207 → 65 | 661 → 609 | 173 → 63 |

The Pixel's median wall time fell by 37–47% and its median cumulative
allocation by 69–80%. Its process high-water RSS fell by 5–22%. On
the JVM the corresponding time and allocation reductions were 8–10%
and 63–77%. The largest JVM RSS sampled after a scan **rose** by
7–23%. Allocation measures all bytes allocated over a scan. RSS
includes resident heap pages, runtime code and other mappings.
The two measurements can move in different directions. In separate
eight-scan G1 diagnostics, the four processes recorded 43 young
collections before and 16 after. WeChat reached 430 MiB before its
last collection, up from 325 MiB. Both runs retained 10 MiB just after
that collection. These diagnostics support a difference in collection
frequency without establishing the cause of every RSS change. JVM P95
increased for WeChat and Douyin in this run. With 11 pairs the
nearest-rank P95 is the slowest observation. Another 11 pairs after
builds finished gave WeChat P50 of 2,475 → 2,204 ms and P95 of
4,191 → 3,383 ms. Douyin measured 1,373 → 1,222 ms and
1,424 → 1,455 ms respectively. Treat the JVM tail as variable.

### Pixel diagnosis

The [Pixel phase measurements](stages.csv) ran each workload three times. The figures below
are from the third pass and are diagnostic. Use the interleaved
measurements above for performance comparisons.

* The original staging path called a public streaming API that
  materialized an independent array for every output chunk. Inflating
  WeChat's large entries without writing them allocated 349 MB. The
  block reader verified the same size and CRC with about 5 MB of
  allocations. Both paths charge the same output budget. Writing
  with a reusable private block brought staging allocation down
  from 334 MB to 9 MB. The caller's temporary files still contain
  the same 305,695,696 bytes.
* QQ took 617 ms to parse the staged files, including dependency
  and symbol queries. A separate dependency-only pass took 4 ms.
  Cursor reuse alone brought parsing to 508 ms with 148 MB allocated.
  Filtering names before creating strings and symbol objects brought
  that to 155 ms and 62 MB. The benchmark supplies the two prefixes
  and checks the binding, type and definition status in its callback.
  Unmatched names still consume the symbol and name budgets. Unicode,
  long and page-crossing strings use the strict decoder.
* Output equality includes every record ordinal and path, dependency
  order and duplicates, ordered JNI names, stripped state and failure
  category. All four per-APK SHA-256 digests match across builds and
  runtimes for the 777 entries. Each subsequent round compares actual
  results to the same build's untimed reference. A separate JVM check
  over all symbol tables compared 521,222 symbol callbacks, raw dependency
  bytes, table identities, summaries and errors without prefix selection.
  The digests matched. Existing differences from LibChecker remain
  documented below.

Each APK ran in two persistent workers, one per build, with a fresh
archive per scan, the same warm filesystem cache, a 1 MiB staging
threshold, three warmup pairs and 11 measured pairs in alternating order.
JVM workers used Corretto 17.0.11 and a 1 GiB heap. Pixel workers used
ART on the same USB Pixel 9a. The timer excludes serialization, digest
comparison, process startup and RSS sampling. Android uses VmHWM and
the JVM column is the maximum RSS sampled after measured scans.
The input column counts archive budget charges including compressed
ranges. Temporary file I/O is separate. No sample APK is installed.

### Repeating paired runs

Build the comparison JAR as described below. For each revision use
`./gradlew :jvmTestClasses :packageAndroidDeviceTest -Pkapk.marketBenchmark=migration`.
Save the contents of `build/classes/kotlin/jvm/{main,test}` under
`build/elf-perf/<label>/{main,test}`. Push each test APK as
`<label>.apk` to one shell directory created with `mktemp -d`, make
it read-only and save the directory name in `build/elf-perf/device`.
Set `DETAIL_CP` to the JVM runtime dependencies excluding kapk itself,
`DETAIL_JAVA` to the Java executable, `ANDROID_SERIAL` to the USB device
and `DETAIL_DEVICE_INPUTS` to the device folder containing the same
four APKs. Use the corresponding benchmark adapter in each build.
The original adapter filtered names inside the symbol callback.
The intermediate `cursor` build reused blocks and cursors with that
same callback. The final adapter supplied the prefix list to the reader.

```sh
python3 benchmarks/market/elf/paired.py jvm before after > build/elf-perf/jvm.log
python3 benchmarks/market/elf/paired.py android before after > build/elf-perf/android.log
python3 benchmarks/market/elf/paired_report.py build/elf-perf/jvm.log build/elf-perf/android.log
```

Pass an APK path followed by `profile` to `io.github.libchecker.kapk.DetailMain`
to reproduce the individual stages. Remove the test APKs and shell
directory when finished.

### Pixel comparison with the LibChecker reader

A second run used the existing migration driver, with the reference
and optimized implementations alternating in the same ART process.
Each cell shows reference → optimized over 11 measured pairs.
This baseline differs from the earlier paired build comparison.

| APK | P50 ms | P95 ms | Median CPU ms | Median allocation MB |
| --- | ---: | ---: | ---: | ---: |
| WeChat | 2263 → 1776 | 2379 → 1899 | 2210 → 1753 | 202 → 118 |
| QQ | 1493 → 1046 | 1572 → 1265 | 1438 → 1038 | 146 → 128 |
| Douyin | 1763 → 1465 | 1869 → 1629 | 1735 → 1444 | 185 → 127 |
| Bilibili | 844 → 652 | 914 → 705 | 763 → 645 | 109 → 65 |

The original 19 detail differences were identical by path and
failure category. Eighteen entries fail on both sides with different
error categories. The remaining entry, WeChat's `libwechatnormsg.so`,
has an invalid section index. Keep the consumer fallback until its
compatibility policy is settled. These figures cover the detail
benchmark only. They do not measure the application's UI or layout scan.

### Optimized build validation

The JVM suite ran 255 tests including 18 ELF tests. Android host ran
243, Pixel 9a ran 248, macOS arm64 ran 230, JS browser ran 236 and
Wasm JS browser ran 234. Chrome 159 ran both web suites. The separate
consumer ran 11 JVM tests and compiled on Android, macOS, JS and Wasm.
The tests exercise unmatched malformed strings, cross-page names,
duplicate and overlapping prefixes, callback errors, budget exhaustion,
staging CRC failures and fallback on a borrowed source. No release
version changed.

The existing API 24 R8 9.5.29 batch consumer changed from 306,536
to 306,540 raw DEX bytes and from 164,974 to 164,968 bytes with zlib-9.
The overview consumer stayed at 274,404 raw bytes and changed from
147,958 to 147,953 compressed bytes. These consumers measure the
effect on existing callers. They do not exercise the ELF query.

## Original migration results

The JVM and Pixel agreed on all counts and differences. AAPT2 identified
362 distinct compiled files of resource type `xml` across the four builds.
Their paths are obfuscated. Each row includes the manifest as well.

| APK | XML complete / partial / failed | All .so paths | Strict layouts | Matching complete details | Staged files | Staged MiB |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| WeChat | 136 / 0 / 3 | 220 | 205 | 204 | 52 | 291.5 |
| QQ | 47 / 0 / 5 | 191 | 189 | 189 | 27 | 202.3 |
| Douyin | 72 / 0 / 0 | 239 | 238 | 238 | 42 | 194.9 |
| Bilibili | 103 / 0 / 0 | 127 | 127 | 127 | 22 | 74.7 |

The checked event visit and both renderers have the same status for
each input. Both renderers produce identical text and issues. Eight
XML text records contain a zero-sized typed value. They are WeChat
`r/b/{b5,ba,c6}.xml` and QQ `r/m/{a,a8,eggs_config,o,p}.xml`.
The fixed-width hex attribute exception cannot validate these text
records. All four manifests succeeded.

Layout checks compare ELF type, minimum load alignment and stored ZIP
alignment. Detail checks compare dependency bytes mapped one-to-one to
characters, defined global JNI functions from the first symbol table
in order with duplicates, and the absence of a static table. Consumer
policy stays in this benchmark. The reader exposes unfiltered symbols.

* Sixteen paths have no ELF magic. They include WeChat's seven pairs
  of ordinary and `.$cso.so` names, `libcso.meta.so` and Douyin's
  `libsm_impl.so`. Both readers fail their details. The reference
  throws I/O errors where kapk reports malformed input.
* QQ's `libMiniAppCore.so` has an invalid ELF version and header size.
  The legacy parser reports type 3 without a minimum alignment.
  `libuvjni.so` is 74,752 bytes but its first load spans 177,536 bytes.
  The legacy parser reports 65,536-byte alignment. Both fail detail
  reads. Neither file supplies a validated load segment for recovery.
* WeChat's `libwechatnormsg.so` has 23 sections. A dynamic symbol at
  offset 3,600 references section 23, outside indices 0 through 22.
  The legacy reader checks only for a nonzero index. kapk fails the
  symbol query. Keep the previous detail path for this case.
* The synthetic ELF32 big-endian fixture stores section link 2 as
  `00 00 00 02`. The historical half-word read yields 0. The common
  reader uses the full 32-bit link in both byte orders.
* QQ's `libv8jni.so` previously exceeded the standalone file input
  budget on random string-table reads. The 4 KiB file pages and
  on-demand cache brought it within the original budget on both hosts.

## Original timing and scope

Each number below is the median for one full APK in milliseconds.
The left number uses the reference policy and the right uses kapk.

| APK | Pixel layout | Pixel detail | JVM layout | JVM detail |
| --- | ---: | ---: | ---: | ---: |
| WeChat | 46.8 / 61.4 | 2195 / 3110 | 18.5 / 27.3 | 2167 / 1833 |
| QQ | 105.0 / 38.9 | 1268 / 1846 | 52.3 / 32.1 | 1449 / 1264 |
| Douyin | 73.4 / 95.3 | 1709 / 2397 | 18.9 / 24.0 | 2245 / 2193 |
| Bilibili | 28.8 / 31.9 | 613 / 881 | 10.0 / 14.0 | 959 / 841 |

Keep the existing Android paths pending further measurements. Pixel
detail scans used about 40–46% more wall time. Both paths share the
small-entry input threshold. The candidate stages every large compressed
file, validates its CRC, opens a second file and decodes every symbol
name in the selected table. The reference can avoid reading the entire
tail and filters by symbol metadata before reading names. Cumulative
allocation on the Pixel grew from 109–202 MB to 207–582 MB. The layout
paths inflate equal prefixes. The reference reads through an input
stream while kapk retains a bounded prefix and validates each load.
QQ is sensitive to large invalid offsets in the legacy reader. These
are aggregate comparisons and do not isolate individual costs. JVM
tails varied during the run. A second 11-pair JVM run on Douyin
gave detail P50 of 2,136 / 2,097 ms and P95 of 2,920 / 3,309 ms.
No general speedup is inferred.

The reference uses kapk for stored layouts, the legacy stream parser
for compressed layouts, and a lazily opened platform ZIP for large
details. Small details try strict kapk dependencies before falling back
to the reference parser. This exercises selected records in a fresh
archive with a warm filesystem cache. It excludes UI, package selection,
renaming and retry logic. A separate pass checks results and meters
kapk archive reads. The platform ZIP, temporary file reads and any
legacy spill I/O are outside those counters. Explicit staging writes
are reported separately. A zero or missing counter does not establish
zero physical disk traffic.

The benchmark alternates three warmup pairs and eleven measured pairs
after an untimed reference pass. It checks each result against its own
reference outside the timer. The XML measurement uses extracted bytes
and reverses visit/plain/tokens order on alternate rounds. JVM allocation
is for the calling thread. Android uses ART's process allocation counter.
Peak RSS covers a whole comparison process, including both paths. The
JVM test worker peaked at about 687 MiB sampled once a second. Pixel
VmHWM was 406, 424, 405 and 417 MiB for WeChat, QQ, Douyin and Bilibili.
These peaks include runtime and mapped files and cannot be attributed
to an individual query.

### Additional checks

[Full buffering and prefix reads](layout.csv) cover both fresh opens and
a reused index on the same four inputs. Each row includes 11 measured
rounds and a separate I/O pass. Directory midpoint reads dropped from
one to zero on a reused index. The four layout counts and normalized
hashes matched across the JVM and Pixel. The JVM entry runs overlapped
build activity, so use their byte counts for comparison and treat their
timings as diagnostic.

A separate JVM run recorded JDK Flight Recorder `jdk.FileRead` and
`jdk.FileWrite` events with zero threshold for the caller's staging
file. Each large compressed entry was staged once. These are logical
file bytes, including read-ahead. OS cache hits can avoid disk access.

| APK | Staging writes | Paged reads |
| --- | ---: | ---: |
| WeChat | 305,695,696 | 7,924,688 |
| QQ | 212,144,421 | 10,246,077 |
| Douyin | 204,379,176 | 7,029,800 |
| Bilibili | 78,288,120 | 1,574,136 |

The three JVM file tests also ran with `-Xmx48m` and a 90.3 MiB peak
process RSS. They cover 1 MiB minus and plus one byte, 64 MiB plus
one byte, a sparse section table 100 MiB from the start, cancellation,
simulated write and close failures, and output budget accounting.
The larger-than-heap input could not fit into a single heap array.

The existing API 24 consumer check with R8 9.5.29 reported 306,536
raw DEX bytes for the batch consumer and 274,404 for overview, unchanged
from the 0.2.4 AAR. The corresponding zlib-9 sizes changed from 164,973
to 164,974 and 147,957 to 147,958 bytes. These consumers do not call
the new APIs. A release build of a migrated application remains separate.

## Original verification matrix

The core run completed with zero failures and zero skips on the
executed targets. JVM subsets included 19 XML and 15 ELF tests.

| Target | Tests executed | Additional check |
| --- | ---: | --- |
| JVM | 252 | Independent XML parser and sparse file tests |
| Android host | 241 | Java 17 bytecode |
| Pixel 9a | 246 | Count verified in the instrumentation XML |
| macOS arm64 | 228 | Native file adapters |
| JS browser | 234 | Chrome 159, local file smoke test |
| Wasm JS browser | 232 | Chrome 159 |
| Linux arm64 | 228 | Debian container |
| Linux x64 | 228 | Debian container |
| iOS arm64 simulator | 228 | Swift smoke test |
| iOS arm64 device | 0 | Linked tests and Swift consumer, no physical device run |
| Windows x64 | 0 | Cross-linked tests on macOS, no Windows runtime |

The independent consumer ran 11 JVM tests and compiled on the remaining
targets. The local npm package passed strict TypeScript, runtime APK
and APKS checks. The browser SDK smoke test read the generated base APK
and displayed its package and French label. The new formatter and ELF
queries are Kotlin APIs. No new npm wrapper is implied.

## Reproduce

Use a local LibChecker checkout, JDK 25, Python 3.10+, Android SDK build
tools 37.0.0 and a populated Gradle cache. Run from the kapk root.
The helper builds a local test JAR with no-op logging and a package
bridge. Only the migration benchmark configuration uses this JAR.
Keep it and the APK inputs under `build`.

```sh
sh benchmarks/market/elf/reference.sh ../LibChecker
sh benchmarks/market/elf/xml-paths.sh
./gradlew :packageAndroidDeviceTest :jvmTest --tests '*MigrationTest' \
  -Pkapk.marketBenchmark=migration --console=plain > build/jvm-migration.log
```

On a selected Android device, use a private shell directory for the
benchmark APK and the generated path lists. Supply four device paths
with the same basenames as the local inputs. Verify hashes first.
Run one process per APK. This example assumes paths without spaces.

```sh
dir=$(adb -s "$ANDROID_SERIAL" shell mktemp -d /data/local/tmp/kapk-elf.XXXXXXXX)
adb -s "$ANDROID_SERIAL" push build/outputs/apk/androidTest/kapk-androidTest.apk "$dir/bench.apk"
adb -s "$ANDROID_SERIAL" push build/market-benchmark/xml "$dir/"
adb -s "$ANDROID_SERIAL" shell "chmod 444 $dir/bench.apk"
for apk in "$@"; do
    adb -s "$ANDROID_SERIAL" shell "CLASSPATH=$dir/bench.apk app_process -Djava.io.tmpdir=$dir /system/bin io.github.libchecker.kapk.MigrationMain $dir/xml $apk"
done > build/android-migration.log
python3 benchmarks/market/elf/report.py build/jvm-migration.log build/android-migration.log
```

Remove the shell directory created for this run after verifying the logs.
Run the [original entry modes](../README.md#entry-queries-and-elf-layout)
separately to compare full buffering, a reused index and archive I/O.
