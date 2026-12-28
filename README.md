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
| WeChat 8.0.81 | Pixel 9a | 9.01 / 13.87 | 9.03 / 12.00 | 16.11 / 25.40 | 49.72 / 63.20 | 16.30 / 25.16 |
| QQ 9.5.0 | Pixel 9a | 8.93 / 12.40 | 8.21 / 10.99 | 13.63 / 20.81 | 91.96 / 113.48 | 20.69 / 28.53 |
| Douyin 41.7.0 | Pixel 9a | 13.45 / 17.93 | 13.77 / 17.34 | 21.68 / 42.23 | 120.73 / 150.11 | 24.96 / 32.25 |
| Bilibili 9.24.0 | Pixel 9a | 6.70 / 10.60 | 6.61 / 9.66 | 11.42 / 17.00 | 67.43 / 88.72 | 15.16 / 21.57 |
| WeChat 8.0.81 | Mac JVM | 6.84 / 7.19 | 6.96 / 7.32 | 16.47 / 17.49 | 11.91 / 13.62 | 8.64 / 10.82 |
| QQ 9.5.0 | Mac JVM | 5.60 / 6.06 | 5.62 / 6.06 | 12.94 / 13.45 | 15.16 / 18.53 | 9.12 / 9.54 |
| Douyin 41.7.0 | Mac JVM | 9.32 / 9.99 | 9.30 / 9.88 | 20.38 / 21.11 | 19.50 / 22.58 | 12.61 / 13.53 |
| Bilibili 9.24.0 | Mac JVM | 5.31 / 7.44 | 5.36 / 5.68 | 11.43 / 12.51 | 12.55 / 15.25 | 8.01 / 8.59 |

On these inputs, `Apk.overview` reduced median time by
67.2% to 79.3% on the Pixel and 27.4% to 39.9% on the desktop JVM
compared with the indexed query in the same build.

### Overview on Native and web targets

We also measured Kotlin/Native on macOS and JS and Wasm in headless
Chrome 159. Each cell shows **P50 / P95 in ms**
after 4 warmups and 21 samples. The browser opened a local Blob.
Loading the Blob was outside the timing window.

| APK | macOS arm64 | Chrome JS | Chrome Wasm |
| --- | ---: | ---: | ---: |
| WeChat | 68.77 / 69.60 | 85.40 / 89.60 | 89.00 / 92.00 |
| QQ | 95.09 / 96.50 | 109.70 / 113.40 | 110.40 / 121.10 |
| Douyin | 123.94 / 133.98 | 143.20 / 154.40 | 147.10 / 173.20 |
| Bilibili | 67.99 / 75.71 | 88.30 / 99.50 | 90.70 / 92.30 |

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
| WeChat | 18 | 183.43 | 0.62 / 0.63 | 0.63 / 0.64 | 0.35 / 0.35 |
| QQ | 43 | 430.72 | 1.36 / 1.36 | 1.38 / 1.40 | 0.73 / 0.74 |
| Douyin | 54 | 454.38 | 1.46 / 1.46 | 1.55 / 1.56 | 0.81 / 0.82 |
| Bilibili | 39 | 322.77 | 0.96 / 0.97 | 1.00 / 1.01 | 0.56 / 0.56 |

The desktop JVM read-ahead path reduced median time by
44.6% to 47.3% relative to serial reads in the same run. It
uses a second output buffer. Android uses the serial path.

### Mixed DEX queries in seconds

This serial query reads Kotlin metadata, examines class prefixes and
build markers, and checks string and method operands. It traversed
1,916,310 instructions across the four APKs. Each variant had 3 warmups
and 11 samples with a 512 MiB output budget. P95 is the slowest sample.

| APK | Pixel P50 / P95 | Mac JVM P50 / P95 | Pixel allocated MiB | Mac JVM allocated MiB |
| --- | ---: | ---: | ---: | ---: |
| WeChat | 0.84 / 1.04 | 0.68 / 0.77 | 141.6 | 120.2 |
| QQ | 2.19 / 2.22 | 1.59 / 1.60 | 358.9 | 320.2 |
| Douyin | 1.80 / 1.89 | 1.64 / 1.65 | 218.1 | 178.5 |
| Bilibili | 1.56 / 1.79 | 1.14 / 1.15 | 161.6 | 131.8 |

Allocation is the median cumulative amount per invocation. It can exceed
the live heap size. See the [mixed results](benchmarks/market/mixed.csv)
for byte counters and sampled heap growth.

### Paired comparisons

We alternated each baseline and candidate in the same test build.
These runs isolate the new DEX and browser paths. Each pair produced
matching results. The tables above use the merged library separately.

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
| WeChat | 3.48 / 6.08 | 13.59 / 32.02 | 6.01 / 6.25 | 4.04 / 12.83 |
| QQ | 2.66 / 4.95 | 11.27 / 19.16 | 4.41 / 4.74 | 5.88 / 16.75 |
| Douyin | 4.04 / 4.80 | 8.95 / 19.90 | 7.62 / 7.92 | 5.42 / 14.83 |
| Bilibili | 2.44 / 4.64 | 9.52 / 38.49 | 4.45 / 4.82 | 5.88 / 11.62 |

The [benchmark guide](benchmarks/market/README.md) covers input hashes,
reproduction, memory use and the comparison with the previous build.
The [CSV](benchmarks/market/results.csv) includes timings, byte counts
and allocation counters. The [R8 comparison](benchmarks/README.md#r8-size-for-the-same-consumer)
measures release code size separately.

## Scope

kapk reads files. It does not install, edit, repackage, or verify the
cryptographic signatures of APKs. The instruction reader extracts static references.
The library does not execute code from the archive.
