# DEX and browser comparisons

These paired runs use the [four large APKs](README.md#inputs). Both
paths ran in the same test binary, alternating order. The harness
checked complete results against each other before timing. The
temporary switches are absent from the library. The gate required
at least three inputs to reduce median time by 25% or to halve
median cumulative allocation without a material slowdown.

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
