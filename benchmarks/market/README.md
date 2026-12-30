# Large APK benchmarks

The [timing tables](../../README.md#benchmarks) cover four standalone
APKs. [results.csv](results.csv) contains Android and desktop JVM timings
in nanoseconds, median allocation, sampled heap growth, file reads,
budget charges and inflated bytes. [Native and browser timings](portable/results.csv)
cover the overview query. The APKs stay outside version control.

The [historical paired comparisons](comparisons.md) isolate changes to DEX header
reads, class enumeration, mixed queries and browser reads.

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

## Entry queries and ELF layout

See the [compiled XML and ELF comparison](elf/README.md) for the additional
resource, stream-prefix and scoped detail workloads.

[Entry query results](entry-queries.csv) use the four inputs above on a
Pixel 9a (Android 17) and Apple M2 Pro (macOS, OpenJDK 17). The runner
compares both paths in the same core-only test build. The file cache is
warm. Fresh measurements include opening the archive and closing it.
The two indexed measurements build the index once before timing. The
benchmark raises cumulative budgets only to let queries run repeatedly.

| Case | Baseline | Candidate |
| --- | --- | --- |
| `assets` | `findEntries` matching the `assets/` prefix | `entriesWithPrefix` |
| `suffix` | `findEntries` matching the `.so` suffix | `entriesWithSuffix` |
| `combined` | Both `lib/` and `.so` in the predicate | `entriesWithSuffix` with a prefix |
| `prefix12` | `openInputStream` and `readFully` on each SO | `readEntryPrefix` for 12 bytes |
| `libraries` | `findEntries` applying the standard library path test | `nativeLibraryEntries` |
| `offsets` | `dataOffset` for each standard library | `dataOffsets` for the same records |
| `layout` | Buffer each compressed entry before parsing the layout | `elfLayout` on the record |
| `indexedSuffix` | Same predicate as `suffix` on a reused index | Same suffix shortcut on that index |
| `indexedLayout` | Same layout baseline on a reused index | Same layout query on that index |

Name and offset scans use selective mode. The prefix and layout workloads
use the default index. Both layout paths inspect the same ELF fields, use
paged reads for stored entries and include all 777 paths ending in `.so`.
The comparison isolates the cost of buffering compressed libraries. The
full `elf` query also reads notes and dynamic dependencies, so it runs as
a separate correctness check. Three entries had valid load layouts but
failed the full reader's note bounds check. No result was dropped from
the timing comparison.

The runner checks the result after each timer stops. It alternates the
starting path, with three warmup pairs and 15 measured pairs for most
cases, 31 for indexed suffix lookup and 11 for each layout workload.
P95 uses nearest rank. Positive reductions mean a lower median. Counters
cover cumulative managed allocations, bytes charged against the input
budget, actual inflated bytes, and a separate untimed pass for file reads
and directory midpoint reads. Short reads still reserve the entire
compressed range. RSS is the process high-water mark on Android after
three layout scans, in a fresh process per input and path.

The [R8 size check](../README.md#r8-size-for-the-same-consumer) used the
same API 24 configuration and R8 9.5.29 for the core before and after
adding these APIs. The existing batch consumer grew from 306,188 to
306,536 raw DEX bytes and from 164,768 to 164,973 bytes with zlib-9.
That consumer does not call the new APIs. The overview consumer grew
by 736 raw bytes and 521 compressed bytes.

Use the [Android and JVM instructions](#reproduce-the-android-and-jvm-runs)
with `paths`, `libraries`, `layout`, `reused` and `entryIo` as the modes.
Write `android-<mode>.log` and `jvm-<mode>.log` to the same log directory.
Run Android `reused` in one process per APK and concatenate the four logs.
For RSS, invoke `MarketMain` once per APK per mode with `layoutFull` and
`layoutOnly` and save each output as a separate `rss-*.log` file there.
Run `python3 benchmarks/market/entry_report.py "$out/logs"` for the CSV.

## Optional libdeflate

[libdeflate.csv](libdeflate.csv) compares the two decoders in the same
0.2.3 build. The Pixel 9a ran Android 17 with a minified release consumer
under `app_process`. The M2 Pro ran OpenJDK 17 and a release
`macosArm64` executable. These measurements cover serial scans with a
warm file cache. Startup, native library loading, byte comparisons and
result equality checks are outside the timer. JNI calls and buffer
management during the scan are inside it.

Both variants use `Apk.open(file).use { ... }` with a 512 MiB cumulative
output limit. The baseline sets `maxBufferBytes` to the largest DEX,
leaving room for the existing output array but too little for the optional
workspace. The other variant uses the default 64 MiB. Each timed call
checks the number of native decodes, ordered file headers, completeness
and equality of the entire query result against the system path. Android
and JVM also compare each DEX with `ZipFile`. Native compares the bytes
against system zlib.

| APK | DEX compressed bytes | DEX output bytes | Accelerated / total |
| --- | ---: | ---: | ---: |
| WeChat | 77,457,703 | 192,336,284 | 18 / 18 |
| QQ | 163,031,185 | 451,638,900 | 43 / 43 |
| Douyin | 185,063,334 | 476,448,976 | 54 / 54 |
| Bilibili | 131,225,405 | 338,445,816 | 37 / 39 |

Each invocation builds one index and reads all root DEX entries. The
byte counts above cover their payloads only. Directory and header I/O
are included in latency. Bilibili's `classes2.dex` and `classes33.dex`
are below the 1 MiB output threshold.

`markers` matches the [table query](../../README.md#dex-table-queries-in-seconds).
`mixed` adds annotation and operand work. Three warmup pairs precede 15
measured pairs on Android or 9 on each Mac runtime. Pairs alternate order.
P95 uses nearest rank and equals the maximum for these sample counts.
`reduction_pct` compares the two medians. `paired_reduction_pct` is the
median of per-pair reductions. Android thermal status ranged from 0 to 1.
The Bilibili mixed result was 29.2% by the first measure and 32.0% by
the second. The independent 21-pair `mixed-repeat` reversed the starting
order and recorded 31.8% and 31.7% respectively. The first run stays in
the main table. On macOS Native, QQ mixed P95 rose from 1,580 to 1,585 ms
despite the lower median.

Android CPU time comes from `Process.getElapsedCpuTime()` and allocation
from ART's cumulative bytes allocated. RSS is `VmHWM` after three scans in
a fresh process per variant. PSS is a single `Debug.getPss()` reading at
that point, sensitive to GC timing. The largest RSS increase was WeChat
mixed (319.3 → 358.2 MiB). Memory figures describe the whole process.
The workspace limit only bounds the decoder's arrays, possible copies
and scratch space.

For cancellation, a separate probe observed the worker inside JNI before
cancelling its coroutine. It checked cancellation propagation, no new
successful decode, and a subsequent read on the same archive. Across 25
samples per APK, cancel-to-join time was 0.756 ms at P50, 2.074 ms at
P95 and 3.439 ms at maximum. Cancellation latency depends on the device
and scheduling.

To reproduce, put the four APKs named in
[the device runner](../libdeflate/run.sh) in `build/market-benchmark/inputs`.
Run each benchmark separately from the repository root. Set `pixel` to
the logs directory printed by the first command.

```sh
ANDROID_SERIAL="<serial>" benchmarks/libdeflate/run.sh
./gradlew :kapk-libdeflate:decoderBenchmark -Pkapk.decoderBenchmark --rerun --console=plain > build/jvm-decoder.log
./gradlew -p samples/consumer -PkapkAccelerated -Pkapk.decoderBenchmark linkReleaseExecutableMacosArm64
apk=build/market-benchmark/inputs
samples/consumer/build/bin/macosArm64/releaseExecutable/kapk-consumer.kexe \
    "$apk/QQ-9.5.0.apk" "$apk/哔哩哔哩-9.24.0.apk" "$apk/微信-8.0.81.apk" "$apk/抖音-41.7.0.apk" > build/native-decoder.log
python3 benchmarks/libdeflate/report.py "$pixel" build/jvm-decoder.log build/native-decoder.log
```

## Entry reads and XML decoding

[Paired timings](entry-paths.csv) use the same four input files as the
earlier platform runs. The baseline is `182c37f`. Each pair changes
one operation. Positive percentages indicate a reduction in median time.
The CSV includes rejected variants. The acceptance threshold was at least
10% less median time or 20% less cumulative allocation on the target
workload. We also checked P95 across repeated runs.

The Pixel 9a ran Android 17 with the device test APK via `app_process`.
The M2 Pro ran the JVM test worker, macOS arm64 Release and Chrome
Headless 159 for JS and Wasm. These were warm-cache tests. P50 is
the median and P95 is the nearest rank. We alternated the old and trial
order each round. ART counters cover the process and JVM counters cover
the test thread. Empty allocation fields mean the counter was unavailable.

### Reading stored and compressed entries

Each timed call started after opening a fresh archive and finding the
entry. The Android and JVM tests used five warmups and 21 samples per
variant. We compared output with `java.util.zip.ZipFile` outside the
timer.

* `resources` reads the entire stored `resources.arsc`. `asset` reads
  the largest stored entry under `assets/` in each APK. The reference
  copied streaming chunks to an exact-size array. The new reader copies
  each cached page straight into that array and checks CRC incrementally.
  Sparse resource queries still use their paged reader.
* `stream64k` and `stream377` open a blocking stream on `classes.dex`,
  fill a preallocated array with requests of up to 65,536 or 377 bytes,
  read through EOF and close. `firstByte` reads one byte and closes
  without draining the entry. The baseline uses the coroutine reader.
  The trial pulls from the inflater and reuses an 8 KiB output buffer.
  It still bridges suspending work when resolving the local header,
  refilling compressed input or waiting for the budget lock.

The JVM repeat reversed the order and used 31 samples per variant.
Host load varied, especially during the first two runs. Bilibili P95
increased in both for the largest asset and for 377-byte stream requests.
A separate run after the builds finished used 11 warmups and 101 samples
per variant on those two cases. Asset P95 fell from 0.580 to 0.411 ms
and stream P95 from 43.110 to 38.173 ms. The CSV includes all three
runs as `main`, `repeat` and `tail`. Allocation savings were more consistent
than tail latency. The tests did not isolate peak process memory or CPU
time.

### Browser copies and checksums

The browser tests used four warmups and 21 samples. `Dex` denotes
`classes.dex` and `Xml` denotes `AndroidManifest.xml`. All variants use
the browser's raw DEFLATE decoder.

* `copyDex` and `copyXml` time a complete entry read with the original
  bytewise CRC. The trial copies the decoder output into the destination
  with a typed array on JS and four-byte DataView reads on Wasm.
* `crcDex` and `crcXml` hold direct copying fixed and compare bytewise
  CRC with slicing-by-eight. Timings cover destination allocation,
  inflation, copying and validation on an open archive with known data
  offsets. The eight tables occupy 8 KiB. We kept them only on JS.
  Wasm saved just 1.5–3.3% on the primary DEX.
* `copyDexWithBulkCrc` and `copyXmlWithBulkCrc` hold slicing-by-eight
  fixed and change only the output copy. On JS this isolates the copy
  improvement with the final checksum implementation. The corresponding
  Wasm rows are experimental. Use `copyDex` and `copyXml` for the retained
  Wasm configuration.

### UTF-16 trials

We timed 21 measurements after 11 warmups using bytes already extracted
from each APK. `manifest` parses a full binary manifest. `xmlPool`
decodes every string in its UTF-16 pool. `typePool100` decodes the first
resource package's type-name pool 100 times using the same in-memory
pool reader. The four type-name pools have only 21–23 names each.
The global resource pools use UTF-8.

JS used TextDecoder with BOM preservation. A possible replacement
character triggers the original code-unit reader. Native copied the
little-endian code units into a pinned character array. The repeat rows
combine three more macOS Release processes. Across those runs median
time to decode every XML pool string fell 62.7–67.5%. Full manifest
medians fell 6.6–26.9%, with wide P95 variation. Douyin P95 rose from
37.41 to 50.40 ms in the repeat after falling in the first run. We limited these changes
to binary XML strings of 1–4,096 code units. Longer strings keep the
cancellation checks in the original loop. Resource tables keep their
original decoder. Android and JVM rejected the UTF-16LE String constructor
after it increased full manifest time and allocation on all four inputs.
Wasm keeps its existing decoder.

### Artifact sizes

Compared with the preceding build, the JS module grew from 517,112 to
519,802 bytes. Gzip grew from 141,868 to 142,563 bytes and Brotli from
114,312 to 114,806 bytes. The existing API 26 R8 profiles ranged from
5,884 fewer DEX bytes for the manifest reader to 188 more for the overview.
The class visitor grew by 176 bytes. Those consumers do not exercise
the blocking InputStream adapter. These are whole-build deltas.

### Agreement checks

All four files ran on Pixel 9a, JVM, macOS arm64, Linux arm64 and x64,
iOS Simulator arm64, and JS and Wasm in Chrome Headless 159. The checks
required complete results and compared package name, entry count, root
DEX count, native library count, full manifest component count, primary
DEX class count and ordered class descriptor hashes. They also compared
hashes of sorted locales, primary DEX bytes, the whole resource table and
the largest stored asset. Within each runtime the pull reader had to
reproduce the primary DEX byte for byte. These checks cover the primary
DEX body and the overview of the other entries.

## Platform measurements

[Paired operation results](platform.csv) use the four input hashes above.
The baseline was `46cdc65`. The version and documentation update
`95e0158` did not change the parser. Each row compares the listed commit
with its predecessor. We kept changes that saved at least
10% in median time or 20% in median allocation and reviewed repeated P95
changes for material regressions. The [Android read-ahead trial](android-read-ahead.csv) used
a separate process and the full DEX marker query.

| Optimization | Commit | Timed operation |
| --- | --- | --- |
| Native CRC32 | `f98412b` | Read the primary DEX through `readEntryTo` and count bytes through CRC verification |
| Direct inflation | `98c8f0e` | Return the complete primary DEX with `readEntry` |
| Class enumeration | `f4cab43` | Visit every class of that entry and accumulate descriptor hashes in order |
| Stream buffer reuse | `e8687ab` | Open a stream, read into a preallocated destination in requests of up to 64 KiB, check EOF and close |
| LZ4 block copying | `20a3508` | Decode a complete block or copy 4,096 bytes starting at half the uncompressed size |

Each benchmark above opened a fresh archive and looked up `classes.dex` before timing.
The uncompressed sizes for WeChat, QQ, Douyin and Bilibili were 9,002,240,
10,678,008, 8,009,856 and 10,180,656 bytes. The LZ4 benchmarks used one independent
`LZ4_compress_default` block per DEX. Both range readers validated the
whole compressed block. Pixel outputs were checked against the corresponding
`java.util.zip.ZipFile` bytes outside the timer.

* On the M2 Pro, the macOS arm64 Release executables ran in baseline,
  candidate, candidate, baseline order. Each process made two warmups and
  11 timed calls per APK. Maximum process RSS across each pair of runs
  was 28.4 → 31.6 MiB for streaming reads, 70.9 → 59.3 MiB for direct
  inflation and 33.3 → 32.4 MiB for class enumeration. RSS includes runtime and untimed work.
* The Pixel 9a ran debug test APKs via `app_process` in the same order
  with five warmups and 21 samples per run. Allocation and CPU columns
  use ART's process allocation counter and process CPU time. A zero
  allocation delta can be below counter resolution.
* The JVM test alternated the previous and current implementations in
  one process with seven warmups and 21 samples each. Allocation counts
  cover the test thread. P95 uses nearest rank. The CSV leaves unmeasured
  counters blank. These warm-cache runs do not measure cold storage.
* The four inputs also ran on Android, JVM, macOS arm64, Linux arm64
  and x64, iOS arm64 Simulator, and JS and Wasm in Chrome Headless 159.
  We compared package names, entry, DEX and native library counts,
  sorted locale hashes, primary DEX content hashes, class counts and
  ordered descriptor hashes. Each runtime checked the entire primary DEX
  against its pull reader and raw LZ4 output. The other DEX bodies were
  outside this cross-platform check.

[Two more JVM runs](pull-repeat.csv) reversed the starting variant
for 41 samples, then used the original order for 61. The allocation
reduction held. Douyin P95 rose from 35.48 to 37.09 ms in the first
run, 55.64 to 61.04 ms in the second and 35.17 to 36.09 ms in the
third. Across the three runs its median improved by 2.9–4.1%.
Bilibili median time rose by 4.9% in the third run. We kept buffer reuse
for its allocation savings. Tail latency can increase on the JVM.

Running `python3 benchmarks/r8_size.py --dex --scan --overview` with
R8 9.5.29 at API 26 gave the same DEX and compressed sizes as the baseline.
These consumers cover the existing APK queries. They do not call the
new stream or raw LZ4 APIs.

### Android read-ahead experiment

The candidate exposed the existing JVM two-buffer implementation to
Android without changing the serial default. Each invocation opened
a fresh file, used a 512 MiB output budget and ran the full marker query
on all root DEX files. We alternated order within each pair for three
warmups and 21 measurements per variant. Each result had to equal its
serial reference, including entry order. The same query with a 1 KiB
parallel buffer limit also returned the serial result.

All four median times increased. Process CPU time rose by 81–117% and
median allocation rose by 38–64%. P95 did improve for Bilibili and Douyin,
but neither met the time or allocation threshold. These results apply
to sustained runs on this Pixel. CPU placement and temperature were not
controlled. Android retains serial scanning. Desktop JVM read-ahead is
unchanged.

In a separate run, two coroutines scanned QQ and Bilibili concurrently.
Allowing each scan to use two workers increased median elapsed time
from 2.02 to 2.15 seconds and process CPU time from 3.05 to 5.83 seconds.
This pair had three warmups and five samples per variant, so P95 is
the slowest sample. The 1 KiB fallback and concurrent pair were checked
against the same reference values.

## Method

The Pixel 9a ran Android 17 (API 37) with a 256 MiB ART heap.
The same debug test APK ran the archive, marker and mixed queries.
Its SHA-256 was
`ba2550d5825942b42658638e77ef3ec98ce63145b35edab66bf3c950272962db`.
Android's `app_process` read the APKs directly from shared storage.
The Mac used local copies on an M2 Pro with 32 GiB of memory, macOS
27.3 and an OpenJDK 17.0.11 test worker with a 1 GiB heap.
Both runners hashed the inputs before timing. The file caches were warm.
Timings exclude process startup, installation and file transfers.

The suite requires complete results. It compares archive and marker values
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
- **Mixed** runs the [annotation and instruction query](comparisons.md#dex-projection)
  serially with the same 512 MiB output limit. The preflight compares
  the full result twice and checks the DEX headers. It retains the hash
  only, so a large reference list does not stay live during timed reads.
  It checks the hash after stopping each timer. The [mixed CSV](mixed.csv)
  reports 3 warmups and 11 samples per APK and runtime. At that sample
  count P95 is the maximum observed latency.

The seven archive operations alternate direction and rotate the starting
position. Each gets 7 warmups and 31 samples. The marker pass uses 3 warmups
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
| WeChat | Pixel 9a | 3.7 / 3.8 | 3.7 / 3.8 | 5.7 / 5.8 | 11.0 / 11.2 | 8.6 / 8.7 | 21.0 / 21.1 | n/a |
| QQ | Pixel 9a | 3.9 / 4.0 | 3.9 / 4.0 | 5.1 / 5.2 | 15.7 / 15.8 | 10.6 / 10.7 | 28.7 / 28.6 | n/a |
| Douyin | Pixel 9a | 6.6 / 6.7 | 6.6 / 6.7 | 8.8 / 8.9 | 19.3 / 19.4 | 13.9 / 14.0 | 30.9 / 30.9 | n/a |
| Bilibili | Pixel 9a | 2.9 / 3.0 | 2.9 / 3.0 | 4.0 / 4.1 | 12.7 / 12.9 | 9.1 / 9.3 | 24.0 / 24.2 | n/a |
| WeChat | Mac JVM | 3.2 / 4.0 | 3.2 / 4.0 | 5.5 / 6.0 | 11.1 / 12.0 | 7.6 / 8.4 | 21.1 / 20.2 | 34.5 / 32.8 |
| QQ | Mac JVM | 3.2 / 3.8 | 3.2 / 4.0 | 4.6 / 5.0 | 16.2 / 16.7 | 8.9 / 9.1 | 29.0 / 29.8 | 43.6 / 45.4 |
| Douyin | Mac JVM | 5.5 / 6.0 | 5.5 / 6.0 | 8.0 / 8.9 | 19.8 / 20.6 | 11.8 / 12.4 | 30.8 / 28.5 | 42.5 / 33.0 |
| Bilibili | Mac JVM | 2.4 / 3.0 | 2.4 / 3.0 | 3.7 / 4.0 | 12.9 / 12.9 | 8.0 / 8.1 | 23.9 / 24.2 | 37.1 / 38.0 |

ART reports process-wide allocations in blocks. A zero median can include
small allocations. The JVM uses the test thread for archive operations
and mixed queries. It sums live thread counters for both marker variants
to include worker allocations. Thread churn can add noise. Compare like operations on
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
| macOS arm64 | WeChat | 92.67 / 94.02 | 62.38 / 63.42 | -32.7% |
| macOS arm64 | QQ | 154.59 / 159.84 | 91.40 / 103.06 | -40.9% |
| macOS arm64 | Douyin | 186.57 / 193.76 | 117.75 / 126.37 | -36.9% |
| macOS arm64 | Bilibili | 107.26 / 113.10 | 63.49 / 66.02 | -40.8% |
| Chrome JS | WeChat | 91.70 / 100.10 | 79.20 / 111.80 | -13.6% |
| Chrome JS | QQ | 129.10 / 163.50 | 98.40 / 113.40 | -23.8% |
| Chrome JS | Douyin | 168.70 / 202.30 | 130.60 / 152.00 | -22.6% |
| Chrome JS | Bilibili | 110.70 / 131.90 | 85.40 / 123.30 | -22.9% |
| Chrome Wasm | WeChat | 140.20 / 300.70 | 113.20 / 344.40 | -19.3% |
| Chrome Wasm | QQ | 263.20 / 584.20 | 198.00 / 408.50 | -24.8% |
| Chrome Wasm | Douyin | 175.80 / 200.60 | 145.20 / 161.30 | -17.4% |
| Chrome Wasm | Bilibili | 109.10 / 122.90 | 90.10 / 98.60 | -17.4% |

A [second browser run](portable/repeat.csv) used the same library sources,
build settings, warmups and sample counts in reverse APK order. The higher
Wasm P95 for WeChat and QQ did not recur. The first two APKs in the
reverse run showed no similar spike. Both runs are included to show the variation.

To repeat the portable comparison, include `portable/OverviewComparison.kt`
in a Kotlin test source set. Call `assess(key) { Apk.open(path) }` on
macOS or `assess(key) { Apk.open(blob) }` in a browser coroutine.
Use the first 12 characters of the sample hash as `key`. The
`PROBE times` records use variant 0 for the indexed query and variant
1 for the filtered overview.

## Additional Pixel measurements

The [traversal measurements](traversal.csv) cover the four APKs above.
We called `dexFiles()` on a fresh archive, a fresh selective archive
and an open archive after `entries()`. Header reads and early exits used
5 warmups and 21 samples. Full class enumeration used 2 warmups and
9 samples. We compared SHA-256 digests of ordered class data
against [the earlier run](dex-traversal.csv). We timed a rolling checksum
over the path, logical header offset, class ordinal and descriptor.
The full scan read all root DEX entries with a 512 MiB output limit.
The short scan returned `STOP` after 64 classes.

We repeated the DEX marker query on Douyin. For the mixed query, we
processed the four APKs in reverse order. The main tables show the
first run. The [repeat results](repeat.csv) use the same sample counts.
The repeat runs matched the original input hashes, scan summaries
and byte counters.

## Comparison with the previous build

The baseline comes from commit `63657c4`. To inspect those measurements,
run `git show 63657c4:benchmarks/market/results.csv`. Each pair lists the
baseline first and this run second. Time columns show medians. Percent
changes use the original nanoseconds before rounding.
Both runs used a filtered overview and the same serial DEX table query.
The marker workload skips annotation decoding. See the
[mixed query](comparisons.md#dex-projection) for that workload.

These independent runs used the same inputs and hardware. System load
and garbage collection can move timings in either direction. The earlier
[Pixel overview repeat](comparisons.md#overview-repeatability-on-pixel)
compared two runs of the same build and alternated the two query paths.

| Runtime | APK | Overview baseline / current ms | P50 change | DEX baseline / current s | P50 change | DEX allocated baseline / current MiB |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| Pixel 9a | WeChat | 16.89 / 20.38 | +20.7% | 0.61 / 0.60 | -1.7% | 22.2 / 21.0 |
| Pixel 9a | QQ | 20.92 / 20.73 | -0.9% | 1.41 / 1.36 | -4.0% | 30.9 / 28.7 |
| Pixel 9a | Douyin | 30.65 / 29.62 | -3.4% | 1.80 / 1.60 | -11.2% | 33.4 / 30.9 |
| Pixel 9a | Bilibili | 24.21 / 18.31 | -24.4% | 1.30 / 1.14 | -12.6% | 25.5 / 24.0 |
| Mac JVM | WeChat | 8.58 / 3.37 | -60.7% | 0.64 / 0.63 | -0.9% | 22.3 / 21.1 |
| Mac JVM | QQ | 9.05 / 5.39 | -40.5% | 1.37 / 1.36 | -0.4% | 31.4 / 29.0 |
| Mac JVM | Douyin | 12.35 / 5.94 | -51.9% | 1.55 / 1.53 | -1.2% | 33.2 / 30.8 |
| Mac JVM | Bilibili | 7.82 / 3.94 | -49.6% | 1.03 / 1.01 | -1.9% | 25.5 / 23.9 |

## Reproduce the Android and JVM runs

Use the kapk root, a JDK 25 toolchain, Android SDK and an explicitly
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
for mode in archive dex mixed; do
    adb -s "$ANDROID_SERIAL" shell "CLASSPATH=$apk app_process /system/bin io.github.libchecker.kapk.MarketMain $mode $*" \
        > "$out/logs/android-$mode.log"
    ./gradlew jvmTest --rerun --tests '*MarketTest' "-Pkapk.marketBenchmark=$mode" \
        --console=plain > "$out/logs/jvm-$mode.log"
done
python3 benchmarks/market/report.py "$out/logs" > "$out/results.csv"
python3 benchmarks/market/report.py "$out/logs" --mixed > "$out/mixed.csv"
```

Use `probe` for untimed archive and marker checks. Compare the
`MARKET done` lines with the expected input count. Each file name on
the device must have a unique basename when downloading into one folder.
The Android runner uses the shell's file access. The samples stay out
of the test APK. The benchmark source sets are disabled by default.
