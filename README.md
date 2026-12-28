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
an M2 Pro Mac running OpenJDK 17. Timings show **P50 / P95** unless marked otherwise.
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
| WeChat 8.0.81 | Pixel 9a | 9.73 / 13.03 | 9.76 / 17.57 | 20.65 / 33.25 | 24.87 / 46.45 | 16.89 / 29.63 |
| QQ 9.5.0 | Pixel 9a | 9.99 / 15.43 | 9.87 / 19.24 | 15.22 / 34.60 | 33.49 / 75.79 | 20.92 / 48.69 |
| Douyin 41.7.0 | Pixel 9a | 15.66 / 75.19 | 15.48 / 27.06 | 27.39 / 41.03 | 48.69 / 84.27 | 30.65 / 69.12 |
| Bilibili 9.24.0 | Pixel 9a | 10.13 / 16.69 | 9.95 / 19.27 | 18.49 / 26.48 | 35.46 / 66.36 | 24.21 / 41.69 |
| WeChat 8.0.81 | Mac JVM | 6.68 / 7.41 | 6.79 / 7.27 | 16.25 / 17.23 | 11.14 / 12.59 | 8.58 / 9.50 |
| QQ 9.5.0 | Mac JVM | 5.57 / 6.34 | 5.47 / 6.10 | 12.58 / 13.19 | 14.65 / 19.10 | 9.05 / 12.97 |
| Douyin 41.7.0 | Mac JVM | 9.22 / 9.78 | 9.11 / 9.56 | 19.82 / 20.80 | 18.87 / 22.43 | 12.35 / 13.56 |
| Bilibili 9.24.0 | Mac JVM | 5.17 / 5.65 | 5.10 / 5.63 | 11.04 / 11.40 | 11.90 / 14.14 | 7.82 / 8.54 |

On these inputs, `Apk.overview` reduced median time by
31.7% to 37.5% on the Pixel and 23.0% to 38.2% on the desktop JVM
compared with the indexed query in the same build.

### Overview on Native and web targets

We also measured Kotlin/Native on macOS and JS and Wasm in headless
Chrome 159. Each cell shows **P50 / P95 in ms**
after 4 warmups and 21 samples. The browser opened a local Blob.
Loading the Blob was outside the timing window.

| APK | macOS arm64 | Chrome JS | Chrome Wasm |
| --- | ---: | ---: | ---: |
| WeChat | 69.69 / 73.95 | 85.00 / 89.90 | 90.80 / 98.40 |
| QQ | 95.18 / 96.39 | 110.10 / 143.20 | 110.00 / 126.80 |
| Douyin | 123.68 / 124.75 | 153.30 / 187.30 | 146.90 / 164.00 |
| Bilibili | 67.85 / 68.72 | 88.50 / 92.50 | 91.10 / 100.60 |

See the [portable comparison](benchmarks/market/README.md#native-and-browser-overviews)
for the indexed timings and build configurations.

### DEX table queries in seconds

The batch checks a class definition, a pool string and D8/R8 prefixes
across every root DEX. It does not walk method bodies. Every root DEX
in these inputs uses DEFLATE. The cumulative output budget was 512 MiB
for this batch. The fresh archive queries used the default byte budgets.
Each variant had 3 warmups and 21 samples.

| APK | DEX files | Inflated MiB | Pixel serial | Mac serial | Mac two workers |
| --- | ---: | ---: | ---: | ---: | ---: |
| WeChat | 18 | 183.43 | 0.61 / 0.62 | 0.64 / 0.64 | 0.35 / 0.35 |
| QQ | 43 | 430.72 | 1.41 / 1.45 | 1.37 / 1.48 | 0.73 / 0.74 |
| Douyin | 54 | 454.38 | 1.80 / 2.04 | 1.55 / 1.62 | 0.82 / 0.91 |
| Bilibili | 39 | 322.77 | 1.30 / 1.36 | 1.03 / 1.10 | 0.56 / 0.64 |

The desktop JVM read-ahead path reduced median time by
45.1% to 47.0% relative to serial reads in the same run. It
uses a second output buffer. Android uses the serial path.

### Mixed DEX queries in seconds

This serial query reads Kotlin metadata, examines class prefixes and
build markers, and checks string and method operands. It traversed
1,916,310 instructions across the four APKs. Each runtime had 3 warmups
and 11 samples with a 512 MiB output budget. P95 is the slowest sample.

| APK | Pixel P50 / P95 | Mac JVM P50 / P95 | Pixel allocated MiB | Mac JVM allocated MiB |
| --- | ---: | ---: | ---: | ---: |
| WeChat | 1.10 / 1.21 | 0.68 / 0.80 | 138.3 | 116.3 |
| QQ | 2.97 / 3.16 | 1.62 / 1.70 | 352.1 | 312.2 |
| Douyin | 2.52 / 2.56 | 1.64 / 1.76 | 210.5 | 169.5 |
| Bilibili | 1.99 / 2.04 | 1.14 / 1.16 | 157.4 | 126.9 |

Allocation is the median cumulative amount per invocation. It can exceed
the live heap size. See the [mixed results](benchmarks/market/mixed.csv)
for byte counters and sampled heap growth.

### DEX header reads and class enumeration

Each cell shows the median **before → after** on the Pixel 9a.
The three `dexFiles()` columns show fresh and reused archives. The last
two measure a full `visitDexClasses` traversal after the header change.
The two changes were measured independently in paired builds.

| APK | Fresh index ms | Selective ms | Existing index ms | All classes s | All classes allocated MiB |
| --- | ---: | ---: | ---: | ---: | ---: |
| WeChat | 38.98 → 12.03 | 38.66 → 8.04 | 25.37 → 1.78 | 0.93 → 0.67 | 298.8 → 73.3 |
| QQ | 90.26 → 23.81 | 85.07 → 11.67 | 62.03 → 4.19 | 2.08 → 1.46 | 660.4 → 142.3 |
| Douyin | 103.14 → 29.00 | 102.05 → 15.67 | 71.23 → 5.13 | 2.22 → 1.60 | 706.3 → 156.8 |
| Bilibili | 59.48 → 17.64 | 56.97 → 9.21 | 39.02 → 3.23 | 1.68 → 1.20 | 506.0 → 111.7 |

Checking the name prefix before the DEX regular expression reduced
median time by 91.7% to 93.3% with an existing index.
Selective reads also skip decoding unrelated ZIP names. On Android
and the desktop JVM, the class visitor requests decompressed blocks
as needed. Full enumeration took 28.1% to 29.9% less time
on the Pixel. Median cumulative allocation fell by
75.5% to 78.5% on the Pixel and
73.7% to 77.1% on the JVM. A callback can still stop early.

We measured 21 samples per header path and 9 per full enumeration.
The gains vary by workload. The Pixel's Bilibili P95 rose from 67.06 to
73.01 ms when stopping after 64 classes. The separate
[overview comparison](benchmarks/market/comparisons.md#overview-repeatability-on-pixel)
showed no consistent benefit. See the [paired results](benchmarks/market/comparisons.md#dex-headers-and-class-enumeration)
for P95, byte counts and JVM timings.

### Earlier paired comparisons

We alternated each baseline and candidate in the same test build.
These earlier runs isolate the DEX projection and browser changes.
Each pair produced matching results. We measured the fresh reads
and mixed queries above separately.

| Workload | Runtime | Median time change | Median allocation reduction |
| --- | --- | --- | --- |
| Mixed DEX scan | Pixel 9a | 12.4% to 26.2% faster | 55.7% to 75.4% |
| Mixed DEX scan | Mac JVM | 0.7% slower to 3.4% faster | 53.8% to 71.0% |
| Blob overview | Chrome JS | 26.5% to 29.9% faster | Unmeasured |
| Blob overview | Chrome Wasm | 27.0% to 38.3% faster | Unmeasured |

The DEX projection avoids temporary objects for unselected fields.
The browser batches small ZIP header reads, limits read-ahead during
DEX header probes and reduces copying across the browser boundary.
See the [paired measurements](benchmarks/market/comparisons.md) for
P50, P95, allocation, the exact query and measurement limits.

### Repeated Basic reads

Each path reuses an open archive and its ZIP index. A cache hit avoids
all additional reads and inflation. The hit columns use microseconds.
Each variant had 7 warmups and 31 samples.

| APK | Pixel uncached ms | Pixel hit µs | Mac uncached ms | Mac hit µs |
| --- | ---: | ---: | ---: | ---: |
| WeChat | 3.79 / 5.94 | 13.51 / 51.84 | 5.93 / 6.15 | 3.58 / 13.08 |
| QQ | 2.74 / 4.26 | 9.24 / 23.56 | 4.44 / 4.59 | 6.25 / 11.46 |
| Douyin | 4.91 / 9.65 | 8.51 / 55.79 | 7.49 / 7.77 | 4.21 / 13.21 |
| Bilibili | 3.50 / 4.89 | 9.40 / 67.55 | 4.35 / 4.54 | 3.33 / 13.17 |

The [benchmark guide](benchmarks/market/README.md) covers input hashes,
reproduction, memory use and the comparison with the previous build.
The [CSV](benchmarks/market/results.csv) includes timings, byte counts
and allocation counters. The [R8 comparison](benchmarks/README.md#r8-size-for-the-same-consumer)
measures release code size separately.

## Scope

kapk reads files. It does not install, edit, repackage, or verify the
cryptographic signatures of APKs. The instruction reader extracts static references.
The library does not execute code from the archive.
