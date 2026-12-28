# kapk

kapk is a read-only APK parser for Kotlin Multiplatform. Read a manifest,
resolve a resource, inspect a native library, or list DEX declarations
without installing the APK. A single open archive can serve all of these
queries with one ZIP32 or ZIP64 index.

[LibChecker](https://github.com/LibChecker/LibChecker) is the first planned
consumer. The parser runs independently of Android framework services.
No artifact has been published.

[Architecture](#architecture) · [Benchmarks](#benchmarks) · [Kotlin examples](samples/consumer/src/commonMain/kotlin/Example.kt)

## Use a local checkout

In your project's `settings.gradle.kts`, include the kapk checkout.

```kotlin
includeBuild("../kapk")
```

Add the dependency to your Kotlin Multiplatform module.

```kotlin
kotlin {
    sourceSets {
        commonMain.dependencies {
            implementation("io.github.libchecker:kapk")
        }
    }
}
```

The [consumer sample](samples/consumer/src/commonMain/kotlin/Example.kt)
uses this setup in a separate Gradle build. From the kapk checkout, run
`./gradlew -p samples/consumer jvmTest`. The tests use the checked-in
fixture bytes and need no APK downloads.

| Task | Kotlin entry point |
| --- | --- |
| Read one package identity | `Apk.identity(input)` |
| Read a file overview in one directory scan | `Apk.overview(input, locale = "fr")` |
| Run several queries on one index | `Apk.open(input).use { apk -> ... }` |
| Read selected splits in one scope | `Apk.withSet(input, device) { set -> ... }` |
| Decode a binary manifest supplied by another reader | `ApkManifest.read(xml)` |
| Inspect DEX instructions and reference IDs | `apk.openDex()` or `Dex.tryOpen(bytes)` |

| Platform | Target | Inputs |
| --- | --- | --- |
| Android API 26+ and desktop JVM | Android, `jvm` | File path, byte array, custom source |
| macOS on Apple silicon | `macosArm64` | File path, byte array, custom source |
| iOS devices and Apple silicon simulators | `iosArm64`, `iosSimulatorArm64` | File path, byte array, custom source |
| Linux | `linuxArm64`, `linuxX64` | File path, byte array, custom source |
| Browser | `js`, `wasmJs` | File, Blob, byte array, custom source |

For plain JavaScript or TypeScript, run `./gradlew packJsSdk` with Node.js
and npm on PATH. The [browser SDK](sdk/README.md) is available as
`build/sdk/kapk.mjs` or a local npm tarball in `build/`.

For Swift, run `./gradlew assembleKapkReleaseXCFramework` on macOS with
Xcode. The static framework at `build/XCFrameworks/release/Kapk.xcframework`
contains ARM64 device and simulator slices. The [Swift example](sdk/apple/Smoke.swift)
opens a file, reads the manifest, and follows a resource alias.

## Build and test

Use a JDK 17 toolchain, Android SDK Platform 36, Chrome, and an Android
device or emulator running API 26 or later. Set `ANDROID_HOME` to the SDK
directory and select a device from `adb devices`. The Apple tasks require
an Apple silicon Mac and Xcode. The iOS tests also need a simulator runtime.

```sh
./gradlew assemble
./gradlew jvmTest macosArm64Test jsBrowserTest wasmJsBrowserTest testAndroidHostTest
ANDROID_SERIAL="<serial>" ./gradlew connectedAndroidDeviceTest
./gradlew iosSimulatorArm64Test
./gradlew linkDebugTestLinuxArm64 linkDebugTestLinuxX64
./sdk/checks/linux.sh
```

Replace `<serial>` with the device serial. The browser tasks use headless
Chrome. The Linux script runs cross-compiled tests in isolated Debian
containers and needs Docker with ARM64 and x86-64 support. See
[AGENTS.md](AGENTS.md) for the test fixtures and the optional
[Android benchmarks](benchmarks/README.md) for reader and R8 comparisons.

## Read an APK overview

```kotlin
val info = Apk.overview(bytes, locale = "fr").getOrThrow()
println(info.identity.packageName to info.applicationLabel)
println(info.dexFiles.sumOf { it.header.classes })
```

The result includes a Basic manifest, total ZIP entry count, root DEX
headers, native libraries and their offsets, signing indicators, resource
locales and the application label. A missing or ambiguous manifest fails
the query. Damage in an optional section can yield a partial overview.
Check `issues` before treating an empty list as evidence of absence.

`apk.overview()` on an open archive reuses a complete index if one
exists. Otherwise it checks the whole directory and keeps only the
candidates needed for that query. Call `apk.entries()` first if later
queries also need the full index. A header read does not verify an
entire DEX file or any signature.

## Read a manifest

For a single query use `Apk.identity(input)`, `Apk.manifest(input, query)`
or `Apk.inspect(input)`. The shortcuts close their own archives and borrow
custom sources. Inputs include byte arrays, local paths, Java files on
Android and JVM, and browser blobs. Use `Apk.tryOpen` for a result instead
of an exception, or `Apk.tryBorrow` for custom sources.

Call the suspending API from a coroutine. Use `Apk.open(bytes)` on any
target, `Apk.open(path)` on local platforms, or `Apk.open(file)` with a
browser File or Blob. Run blocking file access on a worker thread.

```kotlin
import io.github.libchecker.kapk.*

suspend fun componentNames(bytes: ByteArray): List<String> =
    Apk.open(bytes).use { apk ->
        val manifest = apk.readManifest(ManifestQuery.Full).getOrThrow()
        manifest.components.orEmpty().map { it.qualifiedName }
    }
```

`Apk.inspect(bytes)` scans for the manifest without retaining an index.
For repeated queries, keep the archive open. `ManifestQuery.Identity`
skips component and permission values. A null list means the section
was omitted. An empty list in a complete result means no declarations.

Use `getOrNull()` or `getOrElse { issues -> ... }` when you need a complete
result. Use `valueOrNull()` to explicitly accept partial evidence.
`map` and `flatMap` preserve prior issues. The hooks `onComplete`,
`onPartial` and `onFailure` return the original result.

Check `ParseResult.Partial` before relying on a negative result. It contains
the available data and a list of issues. `getOrThrow()` accepts only complete
results. Opening an invalid archive throws `ApkException`. Cancellation
propagates to the caller.

`Apk.borrow(source)` leaves a custom `RandomAccessSource` open. Keep its
contents stable. Custom sources buffer compressed ranges up to
`ApkOptions.maxBufferBytes`. File and Blob adapters stream those ranges.

### Manifest declarations and projections

`ManifestQuery()` and `readManifest()` both select `Basic`. This includes
identity, SDK, application, root attributes and overlay. Use `Identity`
for package and split details. `Full` requests all supported declarations.

```kotlin
val query = ManifestQuery.Basic + ManifestField.PERMISSIONS + ManifestField.INTENT_FILTERS
val manifest = apk.readManifest(query).getOrThrow()
val sdkOnly = ManifestQuery.of(ManifestField.SDK)
```

Intent filters include their components. Request `COMPONENTS` with
`METADATA` or `PROPERTIES` to include those fields on components as well
as the application.

Each open archive retains up to two complete results by default.
Concurrent identical reads share the decode. A cached superset serves
smaller queries with unrequested fields omitted. Closing the archive
releases the cache. Set `ApkOptions(maxManifestCacheEntries = 0)` to
disable it. Failed and partial reads stay out of the cache.

Use `ApkManifest.read(xmlBytes, ManifestQuery.Full)` when another reader
already owns the archive. The full result keeps application and component
properties separate, preserves empty intent filters, and lists static
library versions and certificate digests. Inspect `overlay`, `sharedUserId`,
and `compileSdkVersion` on the manifest itself.

For a single flag, request only its element and name. A resource reference
stays typed until the caller resolves it. For example, an unresolved boolean
is different from an explicit false value.

```kotlin
val nodes = apk.readManifestAttributes(setOf("allowBackup"), setOf("application")).getOrThrow()
val flag = nodes.singleOrNull()?.attributes?.android("allowBackup")?.value
val literal = flag?.asBoolean()
val reference = flag?.reference
```

`BinaryXml.manifestAttributes` offers the same projection on compiled bytes.
`BinaryXml.localeConfig` preserves locale references, even when AAPT2 strips
namespaces but retains framework attribute IDs. Metadata distinguishes an
explicit `android:resource` ID from an `android:value` reference. A damaged
optional string can leave its key available in a partial result.

## Inspect ZIP entries

`apk.entries()` builds the shared index in central directory order. Use
`apk.findEntries { it.name?.endsWith(".so") == true }` to keep only matching
entries. With `ApkOptions(selective = true)`, a filter can scan the directory
without building the index. A null name means decoding failed. `rawName()`
returns a copy of the original bytes.

`entry(name)` returns a complete null for a missing entry. Both `entry` and
`containsEntry` report duplicate names as ambiguous. Use the individual
`ApkEntry` objects from the same archive to read those entries by ordinal.

```kotlin
val dex = apk.entry("classes.dex").getOrThrow()
if (dex != null) {
    val offset = apk.dataOffset(dex).getOrThrow()
    var bytes = 0L
    apk.readEntryTo(dex) { bytes += it.size }.getOrThrow()
    println("DEX at $offset, $bytes bytes")
}
```

`readEntry` buffers the full entry up to `maxBufferBytes`. Both `readEntry`
and `readEntryTo` accept a name or an entry. A stream can deliver bytes
before failure. Only a complete read confirms the size and CRC. Exceptions
from your predicate or sink propagate to the caller.

## Resolve resources

Use `applicationLabel` for a literal or a resource reference. The same
query works on an `ApkSet`. For another typed manifest value, pass it
directly to `resources.resolveString`.

```kotlin
val label = apk.applicationLabel("fr").getOrThrow()
val icon = apk.applicationIconPath()
val value = apk.readManifest().getOrThrow().application?.label
val translated = apk.resources.resolveString(value, "fr-CA", fallback = false)
```

A missing label or explicit `@null` yields a complete null. A dangling
reference can yield a partial result. `applicationIconPath()` checks that
the unqualified path exists in its APK. It leaves rendering and device
qualifier selection to the caller.

`resources.locales()` lists packaged locale configurations.
`resources.values(id)` returns variants with their keys, typed values,
and configuration details. `resolve(id, locale)` follows simple aliases,
tries the exact locale, then tries the unqualified value. Disable fallback
with `fallback = false`. Device-specific qualifiers, themes, and complex
resource bags require additional handling by the caller.

Stored tables use bounded random access. Compressed tables are decoded once
per archive within the buffer limit. Reading a single configuration does
not verify the CRC of the entire stored table.

## Read compiled XML

Pass the bytes of a compiled XML entry to `BinaryXml.visit` from a coroutine.
Attributes keep their original namespace, resource ID, raw text, and typed
value. Supply an `include` predicate to skip values you do not need.

```kotlin
BinaryXml.visit(xmlBytes) { event ->
    if (event is XmlEvent.Start) println(event.name.local)
}
```

## Inspect a set of APKs

`ApkSet.borrow(base, splits)` takes open archives and checks package names,
version codes, split names, and dependencies. Keep the archives open while
you use the set. Close them yourself when you finish. Exact locale matches
across all members take precedence over unqualified values. Resolved values
and native library records carry their source split. `apk.resources` and
`set.resources` both implement `ResourceResolver`. Use `values(id)` to
inspect all configurations with their source splits.

`apk.nativeLibraries()` lists direct children of `lib/<abi>/` and reports
the offset of the first data byte. `zipAligned16KiB` is null for compressed
entries. ELF load segment alignment needs a separate check.

`apk.signingInfo()` reports JAR signature file indicators and APK Signing
Block IDs. The result is always `NOT_VERIFIED`. Checking package metadata
does not establish signer identity or whether the APK can be installed.

## Open an APKS or XAPK

```kotlin
suspend fun libraries(bytes: ByteArray): ParseResult<List<NativeLibrary>> {
    val device = DeviceSpec(35, listOf("arm64-v8a"), 420, listOf("fr-CA"))
    return Apk.withSet(bytes, device) { set -> set.nativeLibraries() }
}
```

`withSet` takes the same inputs as the manifest shortcuts. Return a
`ParseResult` from the block. The helper closes selected archives and
the outer archive on return, failure or cancellation. A custom source
stays open. Use `outer.container().getOrThrow()` and `container.openSet`
for explicit variant and path selection.

The APKS reader uses `toc.pb` for variant, SDK, ABI, language, and density
selection. For other targeting rules, inspect `container.variants` and pass
an explicit variant number and member paths. Flat archives use `base.apk`
and root-level `split_*.apk` files. XAPK uses `manifest.json` and the
declared `split_apks` list. OBB files are left alone.

The nested set owns the selected archives. Stored APKs use slices of the
outer source. Deflated APKs share a cumulative buffer limit within the set.
Neither path extracts files to disk.

## Inspect DEX and ELF

- `apk.dexFiles()` lists root multidex entries and header counts, including
  logical files in DEX 041 containers. A header read does not verify the
  entire file.
- `apk.dexIndex("classes.dex", DexQuery(methods = true))` reads class
  descriptors and method references. You can also request fields, strings,
  and types. `Dex.read(bytes)` works on a standalone DEX.
- `apk.elf(path)` and `Elf.read(bytes)` report ELF class, byte order,
  machine, load segments, SONAME, needed libraries, and the GNU build ID.
  Compare `loadAligned16KiB` with the library's separate ZIP alignment.

Both readers use paged access for stored entries. A random-access query
on a deflated entry needs space for its uncompressed contents. Set
`ApkOptions.maxBufferBytes` to control that allocation.

An archive DEX traversal reuses its output buffer after each borrowed
view closes. Android and JVM file and byte-array inputs can inflate
directly into that buffer and use the platform CRC32 implementation.
Independent `openDex` views keep their own storage. The cumulative
`outputBytes` limit still counts every decompressed byte.

### Read selected DEX values

Use `apk.hasClass("kotlin.Metadata")`, `apk.hasClassPrefix("androidx.compose.")`
and `apk.findClasses("com.example.")` to inspect class definitions. Each
location includes the file, class ordinal and descriptor. `hasString`
checks the string pool. `usesString` checks instruction operands.
Check completeness before treating a missing hit as evidence of absence.

Open one `DexView` when several queries need the same DEX. The view
shares decoded strings and prototypes. It borrows the APK or the bytes
passed to `Dex.tryOpen(bytes)`. The original `Dex.open` also returns a result.
Use `Dex.openOrThrow` for the throwing form. Use a separate view for each concurrent reader.

```kotlin
apk.openDex("classes.dex").getOrThrow().use { dex ->
    val markers = dex.stringsWithPrefix("~~R8", maxChars = 16384).getOrThrow()
    val versions = dex.annotations(
        DexAnnotationQuery(types = setOf("Lkotlin/Metadata;"), elements = setOf("mv"))
    ).getOrThrow()
    for (annotation in versions) {
        val mv = annotation.elements["mv"] as? DexValue.ArrayValue ?: continue
        println(annotation.owner to mv.values)
    }
}
```

Prefix queries use the sorted string table. An oversized match is skipped
without decoding its suffix. A string in the table need not appear in code.
The default annotation site is the class. Use `DexAnnotationQuery.sites` to
include fields, methods, or parameters. Unselected element values are skipped
within the same depth and work limits.

### Inspect method bodies

`declaredMethods()` returns definitions with their access flags and
`code_item` locations. Native and abstract methods have no code.
`visitInstructions` walks instructions in file order within each method.
It reports the caller, code-unit offset, width, opcode, and typed operand.
Switch tables and array payloads each occupy a single record.

`findType` and `findMethods` look up table IDs. `findCallers` returns
actual call sites with caller and target IDs and code-unit offsets.
For a custom scan, use the ID visitor. Resolve IDs against the same
logical DEX before closing the view.

```kotlin
val pattern = DexMethodPattern("sample.Api", "load", listOf("java.lang.String"))
val targets = dex.findMethods(pattern).getOrThrow().toSet()
val refs = DexCodeQuery(references = setOf(DexReferenceKind.METHOD))
val callers = mutableSetOf<Int>()
val result = dex.visitReferenceIds(refs) { _, caller, _, _, _, target, _ ->
    if (target in targets) callers.add(caller)
    DexVisit.CONTINUE
}
```

`DexVisit.STOP` ends a traversal by request. `SKIP_METHOD` and `SKIP_CLASS`
limit the remaining scope. A damaged operand can yield partial evidence
from other instructions. Check the result before declaring a reference
absent. A static invocation does not prove a branch ran at runtime.
The reader follows the Android [DEX format](https://source.android.com/docs/core/runtime/dex-format)
and [Dalvik instruction formats](https://source.android.com/docs/core/runtime/dalvik-bytecode).

### Batch DEX queries

Use `scanDex` on an open APK or an `ApkSet` when the same files supply
class evidence, annotation values, and build markers. Each group is
independent. Within a group the filters are alternatives. Within one
filter a single class must satisfy every nonempty category. A string and
a call may occur in different methods of that class.

```kotlin
val evidence = apk.scanDex {
    group("loader") {
        classPrefix("sample.")
        string("asset")
        calls("sample.Api", "load", "java.lang.String")
    }
    group("compose") { className("androidx.compose.runtime.Composer") }
    annotations("kotlin.Metadata") { elements("mv") }
    stringPrefix("~~R8")
}
```

Use `dexScanQuery { ... }` to reuse a plan across archives. The builder
accepts Java binary names and DEX descriptors. `Dex.descriptor("int[]")`
returns `[I`. Repeat a group name to add alternatives. `calls(owner, name)`
matches any overload and `callsNoArgs(owner, name)` selects zero arguments.
Use `poolString` for an exact string table lookup. Empty plans are rejected
before the first read. The lower-level `DexScanQuery` takes descriptors.

Check `evidence` for partial reads before interpreting an unmatched group.
Each file result includes its split, path, logical header offset and matching
class. Method and operand IDs are local to that logical DEX. A null
parameter list matches all overloads. An empty list requires no parameters.

- `visitDexFiles` lends one view at a time and closes it after the callback.
  The default scope covers root multidex names. Use
  `DexEntryScope.INCLUDING_NESTED` for embedded `classes*.dex` entries.
- `visitDexClasses` reads class descriptors without retaining the whole DEX.
  Deflated entries use a bounded offset table and emit in descriptor byte
  order with original class ordinals. Use `visitDexFiles` for random-access
  layouts such as compressed multi-header DEX 041 containers.
- `DexView.scan` can reuse an optional reverse index. Call
  `prepareCallerIndex(maxBytes)` on that view before repeated reference
  queries. The cap covers primitive array storage. Only complete indexes
  are retained. Use `dropCallerIndex()` or close the view to release it.
  Single searches, especially early hits, can be cheaper without an index.

### Optional read-ahead on desktop JVM

```kotlin
val markers = apk.scanDexParallel(maxParallelBufferBytes = 64 * 1024 * 1024) {
    stringPrefix("~~R8")
    stringPrefix("~~D8")
}
```

`scanDexParallel` accepts the same plans as `scanDex` on an archive or
an APK set. For queries requiring every DEX, it can inflate two entries
at once. It processes views, hits and issues in directory order. Members
of a set still run in sequence.

Read-ahead requires a top-level file or byte array and at least two
DEFLATED DEX entries. The smaller of `maxParallelBufferBytes` and
`ApkOptions.maxBufferBytes` must fit both output buffers and inflater
input blocks. If the limits are tight, the source is borrowed or nested,
the DEX layout includes stored entries, or the query can stop early, the
reader uses the normal serial path. Setting `maxParallelBufferBytes` to
zero disables read-ahead. The default `scanDex` always runs serially.

## Architecture

All targets share the Kotlin parsers. Platform adapters handle file
access and raw DEFLATE. The browser SDK and Swift framework call the
same readers.

```mermaid
flowchart TB
    Local["Android, JVM, Native<br/>File handles via Okio"]
    Web["Browser JS and Wasm<br/>Blob slices and streams"]
    Memory["All targets<br/>Bytes or custom sources"]
    Session["ReadSession<br/>Pages and byte budgets"]
    Zip["ZIP32 and ZIP64<br/>Scan or reuse the index"]
    Local --> Session
    Web --> Session
    Memory --> Session
    Session --> Zip
    Zip --> Archive["ApkArchive<br/>Entry reads and offsets"]
    Zip --> Set["ApkSet from APKS or XAPK<br/>Selected member archives"]
    Set --> Archive
    Archive --> XML["Binary XML<br/>AXML events"]
    Archive --> ARSC["Resources<br/>ARSC configurations"]
    Archive --> DEX["DexView<br/>Tables and instructions"]
    Archive --> Native["Native libraries<br/>ZIP offsets and ELF"]
    Archive --> Signing["Signing blocks<br/>Structure only"]
    XML --> Manifest["Manifest fields<br/>Bounded result cache"]
    Manifest --> Values["ResourceResolver<br/>Labels, paths and aliases"]
    ARSC --> Values
    DEX --> Evidence["Batch queries<br/>Optional caller index"]

    classDef input fill:#e6f3f0,stroke:#327568,color:#123e39
    classDef core fill:#e9efff,stroke:#5069aa,color:#152f63
    classDef reader fill:#f4f5f7,stroke:#7b8492,color:#252d3a
    class Local,Web,Memory input
    class Session,Zip,Archive,Set core
    class XML,ARSC,DEX,Native,Signing,Manifest,Values,Evidence reader
```

For a package name, `Apk.identity` locates the central directory and
reads the manifest. It leaves resource tables and DEX files untouched.
For several queries, keep one `ApkArchive` open to reuse the index.
Selected nested APKs have their own indexes and share the outer byte
budget. Each result reports whether that query completed.

## Benchmarks

We measured the same four APKs on a Pixel 9a running Android 17 and
an M2 Pro Mac running OpenJDK 17. Each timing cell shows **P50 / P95**.
The file cache was warm. Fresh reads include opening and closing the
archive.

### Fresh reads in milliseconds

Identity, Basic and Full select manifest fields. Indexed and Overview
return the same Basic manifest, entry count, DEX headers, native library
offsets, signing indicators, locales and default label. Indexed builds
the full ZIP index. Overview keeps only the candidates for this query.
Each operation had 7 warmups and 31 samples.

| APK | Runtime | Identity | Basic | Full | Indexed | Overview |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| WeChat 8.0.81 | Pixel 9a | 8.64 / 12.02 | 8.39 / 16.10 | 16.50 / 25.17 | 50.22 / 68.11 | 15.51 / 21.28 |
| QQ 9.5.0 | Pixel 9a | 8.65 / 13.25 | 8.79 / 13.40 | 14.12 / 18.62 | 94.76 / 115.31 | 19.83 / 27.04 |
| Douyin 41.7.0 | Pixel 9a | 14.43 / 18.18 | 14.03 / 17.39 | 22.38 / 34.61 | 114.23 / 189.76 | 27.17 / 39.50 |
| Bilibili 9.24.0 | Pixel 9a | 6.44 / 10.82 | 6.35 / 11.49 | 11.51 / 22.72 | 68.09 / 81.47 | 15.84 / 21.68 |
| WeChat 8.0.81 | Mac JVM | 6.92 / 7.33 | 6.91 / 8.03 | 16.25 / 21.19 | 11.95 / 13.49 | 8.81 / 9.65 |
| QQ 9.5.0 | Mac JVM | 5.54 / 6.02 | 5.56 / 6.01 | 12.73 / 13.23 | 15.28 / 19.26 | 9.11 / 9.92 |
| Douyin 41.7.0 | Mac JVM | 9.23 / 9.93 | 9.39 / 9.96 | 20.24 / 21.08 | 20.11 / 23.39 | 12.58 / 13.70 |
| Bilibili 9.24.0 | Mac JVM | 5.06 / 5.45 | 5.15 / 5.53 | 11.15 / 11.82 | 12.33 / 14.53 | 7.82 / 8.27 |

On these inputs, `Apk.overview` reduced median time by
69.1% to 79.1% on the Pixel and 26.3% to 40.4% on the desktop JVM
compared with the indexed query in the same build.

### Overview on Native and web targets

We also measured Kotlin/Native on macOS and JS and Wasm in headless
Chrome 159. Each cell shows **P50 / P95 in ms**
after 4 warmups and 21 samples. The browser opened a local Blob.
Loading the Blob was outside the timing window.

| APK | macOS arm64 | Chrome JS | Chrome Wasm |
| --- | ---: | ---: | ---: |
| WeChat | 69.52 / 70.66 | 119.40 / 127.60 | 131.80 / 144.00 |
| QQ | 95.81 / 97.12 | 149.70 / 165.40 | 170.10 / 184.90 |
| Douyin | 125.31 / 129.54 | 193.10 / 212.50 | 228.60 / 242.00 |
| Bilibili | 67.96 / 69.28 | 122.80 / 137.80 | 144.30 / 155.10 |

See the [portable comparison](benchmarks/market/README.md#native-and-browser-overviews)
for the indexed timings and build configurations.

### DEX table queries in seconds

The batch checks a class definition, a pool string and D8/R8 prefixes
across every root DEX. It does not walk method bodies. Every root DEX
in these inputs uses DEFLATE. The cumulative output budget was 512 MiB
for this batch. All archive queries used the default byte budgets.
Each variant had 3 warmups and 21 samples.

| APK | DEX files | Inflated MiB | Pixel serial | Mac serial | Mac two workers |
| --- | ---: | ---: | ---: | ---: | ---: |
| WeChat | 18 | 183.43 | 0.62 / 0.62 | 0.64 / 0.66 | 0.35 / 0.42 |
| QQ | 43 | 430.72 | 1.36 / 1.37 | 1.40 / 1.41 | 0.74 / 0.77 |
| Douyin | 54 | 454.38 | 1.45 / 1.49 | 1.58 / 1.64 | 0.83 / 1.24 |
| Bilibili | 39 | 322.77 | 0.97 / 1.01 | 1.02 / 1.03 | 0.56 / 0.58 |

The desktop JVM read-ahead path reduced median time by
45.1% to 47.5% relative to serial reads in the same run. A second
output buffer increased median allocation by about 12 to 15 MiB.
Android uses the serial path.

### Repeated Basic reads

Each path reuses an open archive and its ZIP index. A cache hit avoids
all additional reads and inflation. The hit columns use microseconds.
Each variant had 7 warmups and 31 samples.

| APK | Pixel uncached ms | Pixel hit µs | Mac uncached ms | Mac hit µs |
| --- | ---: | ---: | ---: | ---: |
| WeChat | 3.48 / 6.41 | 12.86 / 40.85 | 5.92 / 6.43 | 5.21 / 9.33 |
| QQ | 2.54 / 4.89 | 8.54 / 60.95 | 4.36 / 4.58 | 5.79 / 11.92 |
| Douyin | 4.31 / 8.64 | 9.24 / 29.38 | 7.46 / 7.62 | 5.33 / 21.17 |
| Bilibili | 2.53 / 5.56 | 8.22 / 26.65 | 4.33 / 4.49 | 4.04 / 14.62 |

The [benchmark guide](benchmarks/market/README.md) covers input hashes,
reproduction, memory use and the comparison with the previous build.
The [CSV](benchmarks/market/results.csv) includes timings, byte counts
and allocation counters. The [R8 comparison](benchmarks/README.md#r8-size-for-the-same-consumer)
measures release code size separately.

## Scope

kapk reads files. It does not install, edit, repackage, or verify the
cryptographic signatures of APKs. The instruction reader extracts static references.
The library does not execute code from the archive.
