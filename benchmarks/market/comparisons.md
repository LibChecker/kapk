# DEX and browser comparisons

These paired runs use the [four large APKs](README.md#inputs). Both
paths ran in the same test binary, alternating order. The harness
checked complete results against each other before timing. The
temporary switches are absent from the library. The gate required
at least three inputs to reduce median time by 25% or to halve
median cumulative allocation without a material slowdown.

## DEX headers and class enumeration

The [paired CSV](dex-traversal.csv) covers the same four inputs on the
Pixel 9a and desktop JVM. Each cell below shows **baseline → candidate**.
Each pair ran in one binary with alternating order, warm file caches and
the same file adapter. Fresh calls include opening and closing the archive.
An untimed pass measured reads, budget charges and result equivalence.
The counters measure bytes returned to kapk, including read-ahead.

Across five DEX workloads, four APKs and two runtimes, all 40 pairs
had lower median latency and cumulative allocation. Only 24 cut median
latency by at least 25%. Two P95 measurements increased. WeChat with
a fresh JVM index went from 7.02 to 7.18 ms and Bilibili with an early
exit on the Pixel went from 67.06 to 73.01 ms. Every early exit read
16 to 56 KiB more compressed data. The full scans read the same number
of bytes. These results do not establish a gain for every use case.

### Header queries

The test build included the original `dexFiles` implementation from
`981fc2c` under a separate name and the public call from `84b46e1`.
The former runs the root DEX regular expression on all decoded names.
The latter checks the prefix first. In selective mode the directory
scanner also skips unrelated names before decoding them. Both paths
returned the same ordered headers and used identical byte counts.

Each path ran 5 warmups and 21 samples. Fresh calls used the default
index or `ApkOptions(selective = true)`. Reused calls built the full index
with `entries()` before timing. The runner allowed 16 GiB of cumulative
input to cover repeated header probes. No reused call read the midpoint
of the directory again. On the desktop JVM, fresh indexed reads fell
short of the time gate. Selective and reused reads passed.

| Runtime | APK | Query | P50 ms | P95 ms | Median allocated MiB |
| --- | --- | --- | ---: | ---: | ---: |
| Pixel 9a | WeChat | Fresh index | 38.98 → 12.03 | 60.08 → 16.99 | 10.12 → 6.85 |
| Pixel 9a | QQ | Fresh index | 90.26 → 23.81 | 144.39 → 44.57 | 18.74 → 11.90 |
| Pixel 9a | Douyin | Fresh index | 103.14 → 29.00 | 157.66 → 36.75 | 22.00 → 14.53 |
| Pixel 9a | Bilibili | Fresh index | 59.48 → 17.64 | 85.16 → 28.66 | 12.53 → 8.40 |
| Pixel 9a | WeChat | Selective | 38.66 → 8.04 | 69.52 → 11.24 | 8.99 → 3.30 |
| Pixel 9a | QQ | Selective | 85.07 → 11.67 | 137.85 → 14.61 | 16.16 → 4.58 |
| Pixel 9a | Douyin | Selective | 102.05 → 15.67 | 160.34 → 25.20 | 19.66 → 6.97 |
| Pixel 9a | Bilibili | Selective | 56.97 → 9.21 | 78.17 → 12.87 | 10.79 → 3.30 |
| Pixel 9a | WeChat | Existing index | 25.37 → 1.78 | 36.72 → 1.93 | 3.63 → 0.35 |
| Pixel 9a | QQ | Existing index | 62.03 → 4.19 | 76.47 → 6.58 | 7.57 → 0.74 |
| Pixel 9a | Douyin | Existing index | 71.23 → 5.13 | 101.00 → 13.79 | 8.63 → 0.94 |
| Pixel 9a | Bilibili | Existing index | 39.02 → 3.23 | 51.40 → 3.93 | 4.83 → 0.67 |
| Mac JVM | WeChat | Fresh index | 5.58 → 4.66 | 7.02 → 7.18 | 11.09 → 7.22 |
| Mac JVM | QQ | Fresh index | 8.88 → 8.22 | 12.61 → 9.14 | 21.07 → 13.06 |
| Mac JVM | Douyin | Fresh index | 10.43 → 9.00 | 13.53 → 10.28 | 24.61 → 15.65 |
| Mac JVM | Bilibili | Fresh index | 6.41 → 5.85 | 8.14 → 6.62 | 13.93 → 9.06 |
| Mac JVM | WeChat | Selective | 3.22 → 1.57 | 4.05 → 1.97 | 9.62 → 2.93 |
| Mac JVM | QQ | Selective | 5.79 → 3.25 | 6.90 → 4.02 | 17.94 → 4.26 |
| Mac JVM | Douyin | Selective | 6.96 → 3.95 | 7.95 → 6.23 | 21.34 → 6.29 |
| Mac JVM | Bilibili | Selective | 3.85 → 2.20 | 4.57 → 2.46 | 11.81 → 3.04 |
| Mac JVM | WeChat | Existing index | 1.13 → 0.75 | 1.75 → 0.89 | 4.16 → 0.29 |
| Mac JVM | QQ | Existing index | 2.88 → 2.12 | 3.52 → 2.39 | 8.70 → 0.70 |
| Mac JVM | Douyin | Existing index | 3.08 → 2.30 | 6.50 → 2.61 | 9.84 → 0.88 |
| Mac JVM | Bilibili | Existing index | 1.99 → 1.48 | 2.78 → 1.75 | 5.51 → 0.64 |

### Streaming class descriptors

The second build included the previous `visitDexClasses` and descriptor
stream from `84b46e1` alongside the public call from `e1305c4`. Both use
the new DEX name filter. The previous path sends chunks through a
coroutine channel. The current Android and desktop JVM path pulls blocks
from the inflater for file and byte array inputs. It starts with 8 KiB
output blocks and switches to 64 KiB after 64 classes. A full traversal
drains each stream and checks its length and CRC.

All 154 root DEX entries used DEFLATE. We raised the cumulative output
budget from 256 MiB to 512 MiB. Before timing, both branches hashed the
ordered DEX paths, logical header offsets, class ordinals and UTF-16
descriptors with SHA-256. Both returned the same 1,702,942 classes and
consumed the same input and output bytes across all four full runs.
Timed passes checked the traversal summary and a rolling checksum.
The early exit returned STOP at class 64. It can consume different byte
counts and does not verify the remainder of that entry.

Full runs used 2 warmups and 9 samples per path. P95 is the maximum of
those 9 observations. Early exits used 5 warmups and 21 samples.
The full traversal passed the time and allocation gates on the Pixel
and the allocation gate on the JVM. The early exit checks for regressions
and is separate from the full traversal gate. The inflater can read ahead
in larger input blocks even while returning small output blocks.

| Runtime | APK | Query | P50 ms | P95 ms | Median allocated MiB |
| --- | --- | --- | ---: | ---: | ---: |
| Pixel 9a | WeChat | All classes | 930.41 → 668.37 | 951.84 → 680.42 | 298.80 → 73.34 |
| Pixel 9a | QQ | All classes | 2,083.95 → 1,461.80 | 2,092.22 → 1,472.19 | 660.39 → 142.27 |
| Pixel 9a | Douyin | All classes | 2,222.91 → 1,598.12 | 2,419.74 → 1,623.88 | 706.30 → 156.75 |
| Pixel 9a | Bilibili | All classes | 1,676.99 → 1,202.29 | 1,900.26 → 1,256.74 | 505.99 → 111.71 |
| Pixel 9a | WeChat | First 64 | 40.70 → 33.99 | 46.90 → 38.94 | 15.64 → 8.57 |
| Pixel 9a | QQ | First 64 | 32.79 → 30.63 | 58.35 → 46.61 | 14.50 → 12.55 |
| Pixel 9a | Douyin | First 64 | 34.59 → 33.20 | 52.67 → 48.63 | 16.97 → 15.24 |
| Pixel 9a | Bilibili | First 64 | 63.74 → 53.79 | 67.06 → 73.01 | 17.32 → 9.27 |
| Mac JVM | WeChat | All classes | 753.84 → 649.25 | 758.00 → 652.17 | 278.23 → 73.25 |
| Mac JVM | QQ | All classes | 1,667.17 → 1,435.95 | 1,675.34 → 1,438.46 | 622.49 → 142.47 |
| Mac JVM | Douyin | All classes | 1,823.70 → 1,575.59 | 1,929.82 → 1,595.77 | 656.63 → 156.69 |
| Mac JVM | Bilibili | All classes | 1,219.54 → 1,049.50 | 1,228.32 → 1,051.91 | 469.77 → 111.47 |
| Mac JVM | WeChat | First 64 | 27.12 → 24.84 | 28.59 → 26.57 | 15.36 → 8.85 |
| Mac JVM | QQ | First 64 | 14.34 → 13.37 | 15.87 → 14.09 | 15.51 → 13.64 |
| Mac JVM | Douyin | First 64 | 13.35 → 12.49 | 16.35 → 15.26 | 17.91 → 16.38 |
| Mac JVM | Bilibili | First 64 | 37.09 → 34.41 | 38.60 → 35.62 | 17.25 → 9.83 |

### Overview repeatability on Pixel

The overview already filters ZIP candidates. Its timings varied between
runs on the Pixel, especially for Douyin and Bilibili. The main tables
retain the first run. We repeated the full archive suite with the same
APK and test binary, then isolated the change to the DEX name check
in a separate paired build. The paired paths both used the same filtered
list and differed only in the DEX predicate. Each cell shows P50 / P95
in ms after 7 warmups and 31 samples per path.

| APK | First run | Repeat | Paired original | Paired prefix check | Paired P50 change |
| --- | ---: | ---: | ---: | ---: | ---: |
| WeChat | 16.89 / 29.63 | 22.07 / 32.95 | 16.33 / 27.17 | 16.08 / 21.56 | -1.5% |
| QQ | 20.92 / 48.69 | 26.56 / 38.26 | 23.56 / 42.32 | 25.54 / 37.45 | +8.4% |
| Douyin | 30.65 / 69.12 | 36.02 / 52.88 | 29.43 / 41.59 | 29.12 / 54.54 | -1.1% |
| Bilibili | 24.21 / 41.69 | 20.96 / 40.73 | 18.94 / 29.41 | 18.81 / 31.45 | -0.6% |

Three paired medians differed by less than 2%. QQ took 8.4% longer
at P50 while its P95 decreased. These runs show no consistent speedup
for `overview()`. The header gains above apply to standalone queries.

## DEX projection

The [projection data](projection.csv) compares the ordinary scan with
the in-memory projection introduced in `990f555`. It starts from
`e23973d` and measures the projection and subtree skipping together.
It uses the same direct inflater, read budget, DEX traversal and
instruction checks in both branches.

The Pixel 9a and M2 Pro desktop JVM each ran 3 warmups and 11 timed
samples per branch and APK. Each query opens and closes one archive.
The order flips each round. The preflight compares results in full,
then releases the reference before timing to avoid retaining two
large annotation lists. The timed loop checks the result hash after
stopping the clock. Read bytes, inflated bytes, visited methods,
instructions, hits and annotation counts agreed. P95 is the maximum
of 11 observations, so interpret it cautiously.

Use this plan with the serial `scanDex` API and a 512 MiB cumulative
output limit. Run the [mixed workload](README.md#reproduce-the-android-and-jvm-runs)
to measure the current implementation. The alternating pair used temporary
test switches. The timestamps exclude result hashing and heap sampling.

```kotlin
val mixed = dexScanQuery {
    group("encoding") { string("UTF-8") }
    group("method") { calls("java.lang.String", "equals", "java.lang.Object") }
    group("sameClass") {
        classPrefix("androidx.")
        string("UTF-8")
        calls("java.lang.String", "getBytes", "java.lang.String")
    }
    annotations("kotlin.Metadata") { elements("mv") }
    stringPrefix("~~D8{")
    stringPrefix("~~R8{")
}
```

The query visited 154 DEX files, 1,702,942 classes, 117,585 methods
and 1,916,310 instructions. It returned 105,216 annotations. Each APK
matched the first two groups. The third group required both references
in one class and matched none. All four APKs use DEFLATE for every
root DEX. Stored DEX files continue to use paged access.

Each pair is **baseline / projected**. The allocation figure measures
cumulative managed allocations per invocation. It can exceed heap size
as objects become collectible. The [CSV](projection.csv) also records
heap growth from a separate 2 ms sampling pass.

| Runtime | APK | P50 ms | P95 ms | Median allocation MiB | Allocation saved | Faster pairs |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| Pixel 9a | WeChat | 1,054.5 / 896.6 | 1,209.6 / 948.4 | 319.7 / 141.6 | 55.7% | 11/11 |
| Pixel 9a | QQ | 3,877.2 / 2,859.8 | 4,323.1 / 3,167.2 | 1,271.8 / 358.9 | 71.8% | 11/11 |
| Pixel 9a | Douyin | 2,706.5 / 2,371.5 | 2,967.6 / 2,745.0 | 521.1 / 218.1 | 58.1% | 10/11 |
| Pixel 9a | Bilibili | 2,089.3 / 1,770.4 | 2,725.9 / 2,032.1 | 657.6 / 161.6 | 75.4% | 11/11 |
| Mac JVM | WeChat | 690.4 / 675.7 | 693.1 / 677.5 | 259.9 / 120.0 | 53.8% | 11/11 |
| Mac JVM | QQ | 1,653.1 / 1,597.2 | 1,720.4 / 1,686.2 | 998.2 / 318.8 | 68.1% | 10/11 |
| Mac JVM | Douyin | 1,630.1 / 1,623.3 | 1,756.0 / 1,637.7 | 387.2 / 178.5 | 53.9% | 10/11 |
| Mac JVM | Bilibili | 1,127.6 / 1,135.8 | 1,137.9 / 1,145.2 | 454.2 / 131.8 | 71.0% | 0/11 |

All eight runtime and input combinations met the allocation gate.
The Mac JVM timings were close. Bilibili took 0.7% longer at the
median, with lower allocation. Lower allocation does not guarantee
a lower heap peak. For example, the sampled Pixel heap growth on QQ
was about 242 MiB in both branches.

## Browser range reads

The [range data](portable/ranges.csv) compares the complete overview
before and after the browser changes in one development build per
target. The baseline used the filtered overview from `990f555`.
Each ChromeHeadless 159 run used one local Blob per APK, 4 warmups
and 21 timed samples per variant. The harness alternated order and
compared the entire returned overview on every run. Loading the Blob
was outside the timing window.

The candidate batched DEX and native library ZIP headers, started DEX
prefix probes with 2 KiB of compressed input, and reduced copies at
the Kotlin boundary. Batching alone did not meet the timing gate.
The numbers below measure all three changes together. Each pair is
**baseline / batched**.

| Runtime | APK | P50 ms | P95 ms | P50 reduction | Range calls |
| --- | --- | ---: | ---: | ---: | ---: |
| Chrome JS | WeChat | 115.7 / 85.0 | 140.2 / 108.4 | 26.5% | 306 / 89 |
| Chrome JS | QQ | 156.0 / 109.3 | 177.8 / 129.8 | 29.9% | 325 / 108 |
| Chrome JS | Douyin | 199.4 / 142.3 | 228.8 / 161.4 | 28.6% | 413 / 141 |
| Chrome JS | Bilibili | 123.8 / 88.4 | 142.7 / 102.5 | 28.6% | 254 / 98 |
| Chrome Wasm | WeChat | 134.8 / 98.4 | 139.0 / 102.9 | 27.0% | 306 / 89 |
| Chrome Wasm | QQ | 175.9 / 109.6 | 187.7 / 119.9 | 37.7% | 325 / 108 |
| Chrome Wasm | Douyin | 227.6 / 147.9 | 245.2 / 155.2 | 35.0% | 413 / 141 |
| Chrome Wasm | Bilibili | 150.6 / 92.9 | 159.1 / 102.9 | 38.3% | 254 / 98 |

Range calls count explicit reads and compound Blob requests. They exclude
compressed stream pulls. The decoder output columns measure the bytes
returned by the browser stream reader, including the unused tail of its
last chunk. They differ from the library's output budget charges and
do not measure physical disk traffic.

## Reading the results

The [current timings](../../README.md#benchmarks) use separate builds
of the merged code with the comparison switches removed. The DEX table
benchmark there measures class and string table lookups. The mixed query
above also visits instructions and materializes annotation values.
Their timing and allocation figures cover different work.
