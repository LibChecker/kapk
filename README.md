# kapk

[![GitHub Packages 0.2.7](https://img.shields.io/badge/GitHub_Packages-0.2.7-0969da?logo=github)](https://github.com/LibChecker/kapk/packages/3501384)
[![Maven publication](https://github.com/LibChecker/kapk/actions/workflows/publish.yml/badge.svg)](https://github.com/LibChecker/kapk/actions/workflows/publish.yml)

**English**｜[简体中文](README.zh-CN.md)

kapk is a read-only APK parser for Kotlin Multiplatform. Read a manifest,
resolve a resource, inspect a native library, or list DEX declarations
without installing the APK. A single open archive can serve all of these
queries with one ZIP32 or ZIP64 index.

The parser runs independently of Android framework services.

[Optional libdeflate](#optional-libdeflate)｜[Architecture](#architecture)｜[Benchmarks](#benchmarks)｜[Kotlin examples](samples/consumer/src/commonMain/kotlin/Example.kt)

## Install from GitHub Packages

Add the Maven repository to `settings.gradle.kts`. Gradle uses the root
coordinate to select the Android, JVM, Apple, Linux, Windows, JS or Wasm module.

```kotlin
dependencyResolutionManagement {
    repositories {
        exclusiveContent {
            forRepository {
                maven("https://maven.pkg.github.com/libchecker/kapk") {
                    name = "githubPackages"
                    credentials(PasswordCredentials::class)
                }
            }
            filter { includeModuleByRegex("io[.]github[.]libchecker", "kapk(-.*)?") }
        }
        google()
        mavenCentral()
    }
}
```

[GitHub requires authentication](https://docs.github.com/en/packages/working-with-a-github-packages-registry/working-with-the-gradle-registry#authenticating-to-github-packages)
even for public Maven packages. Set `githubPackagesUsername` to your GitHub
login and `githubPackagesPassword` to a personal access token (classic) with
`read:packages` in `~/.gradle/gradle.properties`. Keep the token out of Git.

In GitHub Actions, grant the job `packages: read` and allow the workflow
repository to read the package. Pass these variables to the Gradle step.

```yaml
env:
  ORG_GRADLE_PROJECT_githubPackagesUsername: ${{ github.actor }}
  ORG_GRADLE_PROJECT_githubPackagesPassword: ${{ github.token }}
```

For a Kotlin Multiplatform module, add kapk to `commonMain`.

```kotlin
kotlin {
    sourceSets {
        commonMain.dependencies {
            implementation("io.github.libchecker:kapk:0.2.7")
        }
    }
}
```

For an Android or JVM module, use the same coordinate in `build.gradle.kts`.

```kotlin
dependencies {
    implementation("io.github.libchecker:kapk:0.2.7")
}
```

### Optional libdeflate

For workloads that read entire compressed DEX files, add this dependency
to the same block. Keep the versions aligned. Existing calls such as
`apk.scanDex(query)` and `apk.readEntry(name)` automatically use the
decoder when eligible. The core package alone ships no libdeflate binaries.

```kotlin
implementation("io.github.libchecker:kapk-libdeflate:0.2.7")
```

| Target | How the add-on works |
| --- | --- |
| Android API 24+ | The AAR includes arm64-v8a, armeabi-v7a, x86 and x86_64 libraries and R8 consumer rules. No app setup is required. |
| Desktop JVM | The JAR loads one library from a private temporary directory on macOS or glibc Linux (x64 and arm64), or Windows x64. |
| Kotlin/Native | The KLIB links the decoder statically on the Apple, Linux and Windows targets listed below. |
| Browser JS and Wasm | The dependency resolves in `commonMain`. Both targets keep using the browser's `DecompressionStream("deflate-raw")`. |

Android and JVM discover the add-on on the first qualifying read. Missing
or unloadable binaries leave the platform inflater active. On Kotlin/Native
the linked module registers itself at startup. If a custom linker discards
unused modules, call `io.github.libchecker.kapk.libdeflate.installLibdeflate()`
once in `nativeMain`. To check use in a dedicated test, compare
`io.github.libchecker.kapk.libdeflate.Libdeflate.decodedEntries` before
and after a read. This process-wide counter tracks raw decodes before ZIP
validation.

The decoder handles whole DEFLATED entries from top-level files and byte
arrays. It accepts up to 8 MiB of compressed input and 1–32 MiB of declared
output. The workspace must fit `ApkOptions.maxBufferBytes`, including
both arrays, possible JNI copies and 64 KiB of decoder headroom. Only one
workspace can be active per shared read budget. Prefix and streaming reads,
nested APKs, custom sources, active JVM read-ahead and reads with tight
budgets use the existing platform path.

Cancellation is checked during decoding and CRC calculation. A failed or
cancelled decode keeps its input and produced-byte charges. Corrupt entries
are never retried with a second decoder. See the
[paired measurements](#full-dex-scans-with-libdeflate) for speed, memory
and package size.

### Use a local checkout

For source development, use `includeBuild("../kapk")` in `settings.gradle.kts`
and `implementation("io.github.libchecker:kapk")` in the module. This setup
needs no GitHub credentials.

The [consumer sample](samples/consumer/src/commonMain/kotlin/Example.kt)
supports both paths. Run `./gradlew -p samples/consumer jvmTest` from the
kapk checkout to test local sources. Add `-PkapkVersion=0.2.7` to resolve
the published modules and `-PkapkAccelerated` to include the add-on.

## Choose an API

[Overview](#read-an-apk-overview)｜[Manifest](#read-a-manifest)｜[ZIP entries](#inspect-zip-entries)｜[Resources](#resolve-resources)｜[Compiled XML](#read-compiled-xml)｜[APK sets](#inspect-a-set-of-apks)｜[DEX and ELF](#inspect-dex-and-elf)

| Task | Kotlin entry point |
| --- | --- |
| Read one package identity | `Apk.identity(input)` |
| Read a file overview in one directory scan | `Apk.overview(input, locale = "fr")` |
| Run several queries on one index | `Apk.open(input).use { apk -> ... }` |
| Read selected splits in one scope | `Apk.withSet(input, device) { set -> ... }` |
| Decode a binary manifest supplied by another reader | `ApkManifest.read(xml)` |
| Visit a compiled XML resource of any root type | `BinaryXml.visit(xml) { event -> ... }` |
| Format compiled XML with optional syntax ranges | `BinaryXml.format(xml)` or `BinaryXml.formatWithTokens(xml)` |
| Read dependencies or visit ELF symbols | `apk.elfNeeded(entry)` or `apk.visitElfSymbols(entry, visitor)` |
| Read root DEX headers without keeping a directory index | `Apk.open(input, ApkOptions(selective = true)).use { it.dexFiles() }` |
| Visit class definitions without buffering a whole DEX | `apk.visitDexClasses { file, ordinal, descriptor -> ... }` |
| Inspect DEX instructions and reference IDs | `apk.openDex()` or `Dex.tryOpen(bytes)` |

| Platform | Target | Inputs |
| --- | --- | --- |
| Android API 24+ and desktop JVM | Android, `jvm` | File path, byte array, custom source |
| macOS on Apple silicon | `macosArm64` | File path, byte array, custom source |
| iOS devices and Apple silicon simulators | `iosArm64`, `iosSimulatorArm64` | File path, byte array, custom source |
| Linux | `linuxArm64`, `linuxX64` | File path, byte array, custom source |
| Windows x64 | `mingwX64` | File path, byte array, custom source |
| Browser | `js`, `wasmJs` | File, Blob, byte array, custom source |

For plain JavaScript or TypeScript, run `./gradlew packJsSdk` with Node.js
and npm on PATH. The [browser SDK](sdk/README.md) is available as
`build/sdk/kapk.mjs` or a local npm tarball in `build/`.

For Swift, run `./gradlew :assembleKapkReleaseXCFramework` on macOS with
Xcode. The static framework at `build/XCFrameworks/release/Kapk.xcframework`
contains ARM64 device and simulator slices. The [Swift example](sdk/apple/Smoke.swift)
opens a file, reads the manifest, and follows a resource alias.
For acceleration, build `:kapk-libdeflate:assembleKapkReleaseXCFramework`
and use the single `Kapk.xcframework` under `kapk-libdeflate/build/XCFrameworks/release`.
It already exports the core API. Link only one framework.

## Build and test

**Build and test environment**

- JDK 25 runs the build and provides JNI headers. Android and desktop JVM artifacts retain Java 17 bytecode compatibility.
- Android SDK Platform 36. Set `ANDROID_HOME` to the SDK directory.
- Chrome for browser tests
- Android device or emulator running API 24 or later. Run `adb devices` to list available devices.

**Additional requirements for Apple targets**

- Mac with Apple silicon
- Xcode
- iOS simulator runtime for iOS tests only

**Additional tools for building kapk-libdeflate from source**

- Python 3.12+
- Git
- curl
- Android NDK 27.0.12077973 for Android builds
- Zig 0.17.1 for Linux and Windows cross-compilation, including desktop JAR builds

Set `KAPK_ZIG` to the Zig executable or run the following command in a Python environment to install the pinned Zig wheel.

```sh
python3 -m pip install --require-hashes --only-binary=:all: -r kapk-libdeflate/native/requirements.txt
```

The build downloads and verifies
[libdeflate 1.27](kapk-libdeflate/native/README.md). Maven consumers need
none of these additional tools. Prefix tasks with `:` to build just the core,
for example `./gradlew :jvmTest`.

```sh
./gradlew assemble
./gradlew jvmTest macosArm64Test jsBrowserTest wasmJsBrowserTest testAndroidHostTest
ANDROID_SERIAL="<serial>" ./gradlew connectedAndroidDeviceTest
./gradlew iosSimulatorArm64Test
./gradlew linkDebugTestLinuxArm64 linkDebugTestLinuxX64
./sdk/checks/linux.sh
./sdk/checks/linux.sh --libdeflate
./gradlew linkDebugTestMingwX64
```

On Apple silicon, the last command cross-compiles the Windows x64 test
executable. Run `gradlew.bat mingwX64Test` on Windows to execute the suite.
The [Windows workflow](.github/workflows/windows.yml) checks that tests ran.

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

For other compiled XML files, `BinaryXml.visit(bytes)` emits namespace,
start, text and end events. The root has depth zero. Each attribute
keeps its namespace, local name, resource ID, raw spelling and typed
`AndroidValue`. Use `include` to select attributes. The visitor throws
on invalid input, and earlier callbacks may already have run. Publish
results only after the visit succeeds if the caller needs a complete tree.
Use `BinaryXml.visitChecked(xml, XmlName(null, "manifest")) { ... }`
to require a specific root and receive a `ParseResult`. An invalid
non-root string can leave a key available in a partial result.

For a synchronous reader that already owns the bytes, use
`BinaryXml.visitElements`. Return a visitor only for the subtrees whose
attributes you need. This projection skips text events. Set
`validateStringPool = true` to check lengths, terminators and style
bounds even for strings you skip. The optional `checkCancelled`
callback can interrupt a long traversal. Exceptions from your callbacks
propagate to the caller.

```kotlin
var packageName: String? = null
val result = BinaryXml.visitElements(xml, validateStringPool = true) { root ->
    require(root == XmlName(null, "manifest"))
    object : XmlElementVisitor {
        override fun attribute(attribute: XmlAttribute) {
            if (attribute.name == XmlName(null, "package")) {
                packageName = attribute.stringValue
            }
        }
    }
}
result.getOrThrow()
```

## Inspect ZIP entries

`apk.entries()` builds the shared index in central directory order.
For custom filters, use `apk.findEntries { it.name?.endsWith(".so") == true }`.
With `ApkOptions(selective = true)`, a filter can scan the directory without
building the index. A null name means decoding failed. `rawName()` returns
a copy of the original bytes.

Entry shortcuts, batch offsets and ELF layout queries require kapk 0.2.4 or later.

```kotlin
val allSo = apk.entriesWithSuffix(".so").getOrThrow()
val assets = apk.entriesWithPrefix("assets/").getOrThrow()
val fonts = apk.entriesWithSuffix(".ttf", prefix = "assets/").getOrThrow()
val offsets = apk.dataOffsets(allSo).getOrThrow()
for (entry in allSo) {
    val magic = apk.readEntryPrefix(entry, 4).getOrThrow()
    println("${entry.name} at ${offsets.getValue(entry)}: ${magic.toHexString()}")
}
```

Prefix and suffix filters match the full decoded path literally and
case-sensitively. They skip undecodable names, preserve duplicate records
and include matching directory entries. Include the final slash to match
a directory boundary. An empty filter matches every decodable name.

`readEntryPrefix` accepts a name or an entry and returns exactly the
requested bytes. A negative length or a length beyond the entry fails
with `MALFORMED`. The buffer and I/O budgets still apply. A prefix does
not certify the CRC of the entire entry. `dataOffsets` returns a map keyed
by the supplied entry objects in request order. A foreign entry or a bad
local header fails the batch without returning a partial map.

Use `ApkOptions(selective = true)` for a one-off call to `dexFiles()`,
`nativeLibraries()` or `signingInfo()`. Use `overview()` to get all three
in one pass. For repeated queries, call `entries()` once to build the
shared index.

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

### Pull bytes from a ZIP entry

The ZIP streaming and raw LZ4 APIs require kapk 0.2.0 or later.

Use `withEntryReader` for sequential reads of stored or DEFLATE entries.
The reader belongs to the block. Each read may return fewer bytes than
requested. Returning early releases the reader without draining the entry.
If a suspended read is cancelled, discard the reader and start a new one.

```kotlin
val first = apk.withEntryReader(entry) { reader ->
    val byte = ByteArray(1)
    if (reader.read(byte) == -1) null else byte[0].toInt() and 255
}
```

Only reaching `-1` confirms the size and CRC. A read can throw
`ApkException` after delivering earlier bytes. Each reader has its own
cursor and shares the archive's budgets. Inflation reserves the compressed
range up front and charges each decoded block, even for a short read.
Custom `RandomAccessSource` inputs still buffer the compressed range.

On JVM and Android, `apk.openInputStream(entry)` returns a blocking
`java.io.InputStream`. Use it on a worker thread and close each stream
before closing the archive. Read failures surface as `IOException`.

```kotlin
val magic = apk.openInputStream(entry).use { input ->
    java.io.DataInputStream(input).readInt()
}
```

For legacy ZIP names, `entry.nameOrElse { raw -> ... }` calls your decoder
only when the Unicode path and UTF-8 decoding did not yield a name.
On JVM and Android use `entry.nameOrDecode(Charsets.ISO_8859_1)` when
that encoding is known. This leaves strict lookup unchanged. To match
legacy names, filter with `findEntries` and read by entry object. Multiple
entries may decode to the same string.

For blocking JVM and Android code, `KapkZipFile` opens a file and builds
its index. It lists `java.util.zip.ZipEntry` objects in directory order.
Named lookup takes the first match, including after fallback decoding.
The default fallback replaces malformed UTF-8. Keep strict `ApkArchive`
lookup for critical entries that must be unique.

```kotlin
KapkZipFile(file, fallback = Charsets.ISO_8859_1).use { zip ->
    for (entry in zip.entries()) {
        if (entry.name.endsWith(".so")) println(zip.dataOffset(entry))
    }
    zip.getEntry("assets/version")?.let { entry ->
        zip.getInputStream(entry).use { input -> println(input.read()) }
    }
}
```

Close streams before the file. Skipping bytes consumes them sequentially.
For deflated file entries the reader reuses a private 8 KiB output block.
Only reading through EOF verifies the size and CRC.
For large imports, pass `options = ApkOptions(inputBytes = ..., outputBytes = ...)`
with limits for the entire session, including directory and repeated reads.
The default budgets are 512 MiB of input and 256 MiB of inflated output.
The adapter exposes names, sizes, CRC and stored/DEFLATE methods.
It does not reproduce timestamps, comments or extra fields.

### Read raw LZ4 blocks

For independent blocks inside assets, use `Lz4Block.decodeInto(packed, target)`
with an exactly sized output array. The decoder uses that array as its
match history. On JVM and Android, a stream can copy
only the requested decoded range while validating the whole block.

```kotlin
input.readLz4Block(packedSize, decodedSize, skip, target, offset, count)
```

Validate both sizes against your asset limits first. The stream stays open.
A successful call consumes exactly `packedSize` bytes and retains at most
64 KiB of history and 8 KiB of input. Discard the output on failure.
Invalid block data raises `IllegalArgumentException`. This decoder accepts
raw blocks without a dictionary, frame header or embedded size prefix.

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

### Format compiled XML

These Kotlin APIs require kapk 0.2.5 or later. Use the plain
path when you only need a string. Neither path changes the cost of
`visit` or `visitChecked`.

```kotlin
val text = BinaryXml.format(xmlBytes).getOrThrow()
val formatted = BinaryXml.formatWithTokens(xmlBytes).getOrThrow()
check(text == formatted.text)
for (token in formatted.tokens) {
    println(token.kind to text.substring(token.start, token.endExclusive))
}
```

Tokens are ordered, disjoint UTF-16 ranges in the escaped result. They
cover local tag names, prefixes, attribute names and values, text and
comments. Punctuation such as colons, equals signs and quotes is outside
the ranges. Assign colors in the application.

Feed one `XmlFormatter` per document. You can pass `formatter::accept`
to `visitChecked` or supply expanded names and unescaped string values
from another parser. Close namespaces in reverse order. An empty hint
still requires a matching end event.

```kotlin
val formatter = XmlFormatter(withTokens = true)
val root = XmlName("urn:sample", "title")
formatter.namespace("s", "urn:sample", true)
formatter.start(root, listOf(XmlName(null, "lang") to "en"))
formatter.text("A & B")
formatter.comment("optional")
formatter.end(root)
formatter.namespace("s", "urn:sample", false)
val rendered = formatter.finish().getOrThrow()
```

The formatter buffers a bounded tree until it knows which parents have
mixed content. It preserves text whitespace and attribute order, uses
four spaces per level, and normalizes empty elements to `<name />` unless
`empty = false`. It adds missing namespace bindings only for known URIs.
Compiled string values take priority over raw spelling. Other values
use raw spelling when present, then typed literals or numeric resource
IDs. No resource configuration is selected. Lost comments and source
spellings cannot be reconstructed.

`XmlFormatLimits` defaults to 8,388,608 UTF-16 units and 262,144 tokens.
Plain output allocates no token list. The existing binary input limits
still apply. A recoverable attribute error or unknown type can produce
`Partial` with a placeholder and issues. Inspect `valueOrNull()` to accept
it explicitly. Malformed structure and exhausted limits fail the document.
Cancellation propagates. For manual event feeds supply `checkCancelled`
to the formatter when cancellation is required.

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

[ELF layout](#native-library-entries-and-elf-layout)｜[Selected values](#read-selected-dex-values)｜[Method bodies](#inspect-method-bodies)｜[Batch queries](#batch-dex-queries)｜[JVM read-ahead](#optional-read-ahead-on-desktop-jvm)

- `apk.dexFiles()` lists root multidex entries and header counts, including
  logical files in DEX 041 containers. A header read does not verify the
  entire file.
- `apk.dexIndex("classes.dex", DexQuery(methods = true))` reads class
  descriptors and method references. You can also request fields, strings,
  and types. `Dex.read(bytes)` works on a standalone DEX.
- `apk.elf(path)` and `Elf.read(bytes)` report ELF class, byte order,
  machine, load segments, SONAME, needed libraries, and the GNU build ID.
  Compare `loadAligned16KiB` with the library's separate ZIP alignment.

`openDex`, `visitDexClasses` and `elf` read stored entries in pages.
For annotation queries, `scanDex` can buffer a stored DEX that fits
`ApkOptions.maxBufferBytes` when the source supports direct reads and
the input budget permits it. Lower this limit to keep larger stored
entries paged. A random-access query on a deflated entry needs room
for the entire uncompressed entry within the same limit.

An archive DEX traversal reuses its output buffer after each borrowed
view closes. Android, JVM and Native file and byte-array inputs can inflate
directly into that buffer and use the platform CRC32 implementation.
Independent `openDex` views keep their own storage. The cumulative
`outputBytes` limit still counts every decompressed byte.

By default, a session allows 512 MiB of input and 256 MiB of decompressed
output. The per-entry buffer limit is 64 MiB. A streaming traversal can
exhaust the output budget even when each entry fits in memory. To raise
the cumulative limit for a large APK, pass `ApkOptions` when opening it.

```kotlin
val options = ApkOptions(outputBytes = 512L * 1024 * 1024)
var count = 0
val result = Apk.open(bytes, options).use { apk ->
    apk.visitDexClasses { _, _, descriptor ->
        if (descriptor.startsWith("Lcom/example/")) count++
        DexFileVisit.CONTINUE
    }
}
if (result.isComplete) println(count) else println(result.issues)
```

For a nonstandard entry name or a duplicate selected by ordinal, pass the
`ApkEntry` from that archive to `dexFiles(entry)`, `visitDexFiles(entry)`
or `visitDexClasses(entry)`. These calls keep your selection and skip name
lookup. A physical entry can contain several logical DEX files.

For a caller-owned buffer, `Dex.visitFiles` lends each logical view in
order. Set `byteCount` to the valid prefix when you reuse a larger array.
By default, a legacy DEX data section must end at the declared file size.
Set `allowTrailingData = true` only to inspect a single-header DEX with
an opaque trailer included in its file size. The reader excludes that
trailer from every table and operand read.

```kotlin
val query = DexAnnotationQuery(types = setOf("Lkotlin/Metadata;"), elements = setOf("mv"))
Dex.visitFiles(buffer, byteCount = length) { view ->
    view.visitAnnotations(query) { annotation ->
        println(annotation.owner to annotation.elements["mv"])
    }.getOrThrow()
    DexFileVisit.CONTINUE
}.getOrThrow()
```

### Native library entries and ELF layout

Use `nativeLibraryEntries` to select records
without reading local headers or ELF contents. `STANDARD` selects direct
`.so` children of `lib/<abi>/` and accepts an optional exact ABI.
`ASSETS` searches recursively under `assets/`. `ALL` matches every `.so`
path, including files that may turn out to contain no ELF data.

```kotlin
val libs = apk.nativeLibraryEntries(abi = "arm64-v8a", strictNames = true).getOrThrow()
val bundled = apk.nativeLibraryEntries(NativeLibraryScope.ASSETS).getOrThrow()
for (entry in libs) {
    val result = apk.elfLayout(entry)
    val layout = result.getOrNull()
    if (layout == null) {
        println(entry.name to result.issues)
        continue
    }
    println(entry.name to layout.minLoadAlignment)
    println(layout.zipAligned16KiB to layout.loadAligned16KiB)
}
```

By default the query preserves duplicates and uses decoded names.
`strictNames = true` rejects any undecodable name, a Unicode alias that
changes a path to or from a `.so` name, and duplicate selected paths.
This check examines names outside the chosen scope too, so a renamed
library cannot silently disappear.

`elfLayout` accepts a path or an `ApkEntry`. It reads ELF and program
headers, including `PT_LOAD`, without reading dependency strings or notes.
Stored entries use paged reads. For compressed entries, the decoded prefix
needed to reach the headers must fit `maxBufferBytes`. Custom sources must
also fit the compressed input within that limit. An extended header count
may require reading up to the first section header.
`minLoadAlignment` is the smallest `p_align`. `loadAligned16KiB` also
checks file offsets against virtual addresses. Both are null without
load segments. `storedDataOffset`, `zipAlignment` and `zipAligned16KiB`
are null for compressed entries. Use `apk.elf(entry)` for full ELF details
from a selected record, including dependencies and the build ID.

### Query ELF symbols and dependencies

kapk 0.2.5 adds independent queries for arrays, selected
entries and local files. Existing `Elf.read`, `elf` and layout queries
do not traverse symbol tables. `Elf.needed(bytes)` and
`apk.elfNeeded(entry)` skip notes and return the original bytes of each
`DT_NEEDED` name in order, including duplicates and excluding terminators.
A missing dynamic segment returns an empty list. The full reader still
decodes names as strict UTF-8.

```kotlin
val names = mutableListOf<String>()
val visitor = object : ElfSymbolVisitor {
    var first = true
    // Optional. Omit this override to receive every symbol.
    override fun namePrefixes() = listOf("example_", "plugin_")
    override fun table(table: ElfSymbolTable): ElfTableAction {
        if (!first) return ElfTableAction.SKIP
        first = false
        return ElfTableAction.VISIT
    }
    override fun symbol(symbol: ElfSymbol): Boolean {
        if (symbol.defined && symbol.binding == 1 && symbol.type == 2) {
            names.add(symbol.name)
        }
        return true
    }
}
val summary = apk.visitElfSymbols(entry, visitor).getOrThrow()
println(summary.hasStaticTable to names)
```

`Elf.visitSymbols(bytes, visitor)` uses the same rules. Tables and symbols
follow file order. An empty prefix list selects every name. Prefixes
are case-sensitive and combined with OR. Matching several prefixes
emits a symbol once. Unmatched names still undergo bounds, terminator
and UTF-8 checks and count against the same limits. Short ASCII names
can be checked without constructing a string or symbol object.
Skip all tables to inspect only section headers.
`SKIP` bypasses the table contents. `STOP` or returning false from
`symbol` ends the query with `reachedEnd = false`. Until a static table
is seen or the headers are exhausted, `hasStaticTable` is null.
`hasSections = false` distinguishes an absent section table from invalid
headers. Names must be NUL-terminated UTF-8 within 65,536 bytes.
`ElfSymbolLimits` defaults to one million visited symbols and 64 MiB of
cumulative name bytes including terminators. Discard collected symbols
on failure. Visitor exceptions and cancellation propagate.

Use `Elf.layout(bytes)` for strict layout checks. Explicit recovery via
`Elf.recoverLayout(bytes)` or `apk.recoverElfLayout(entry)` can return
`Partial` for a truncated program table or invalid load record when at
least one complete load was validated. Its minimum alignment describes
only the surviving records. Invalid headers, I/O failures and budget
errors cannot establish partial alignment. Compressed layouts still
read only the required prefix.

### Opt in to partial ELF evidence (0.2.7)

Use `apk.elfLayoutEvidence(entry)` for a single prefix scan when a caller
can display declarations from damaged files. The same query is available
as `view.layoutEvidence()` inside `withDetails` or `withElfDetails`.
`ElfLayoutEvidence` exposes the type, the smallest declared load alignment
and the stored ZIP data offset. With a valid identification and a complete
fixed header, a bad file version or header size leaves only the type and
any independent ZIP offset. No ELF offsets are followed in that case.
For a truncated program table the reader considers complete records only.
A power-of-two or zero alignment can survive an invalid segment range.
Never use partial declarations to certify loadability or page compatibility.
Use strict `elfLayout` when validated load segments are required.

Within a scoped view, choose recovery separately for each detail query.

```kotlin
val result = apk.withElfDetails(entry) { view ->
    view.recoverNeeded().flatMap { dependencies ->
        view.recoverSymbols(visitor = visitor).map { summary ->
            dependencies to summary
        }
    }
}
result.onPartial { _, issues -> println(issues) }
```

* `recoverNeeded()` can read names without `DT_STRSZ` when exactly one
  file-backed load maps the string address. The search stops at that
  load's file boundary and keeps the ordinary string limits. A declared
  size, even an invalid one, is never replaced. An unterminated string,
  missing mapping or missing `DT_NULL` still fails.
* `recoverSymbols()` treats an out-of-range ordinary section index as a
  nonzero definition flag and reports the first such index and record
  offset. The reader never follows the index. Section links, string
  bounds, encoding, visitor selection and symbol limits stay strict.
  `reachedEnd` records traversal progress even on a partial result.

Recovery returns `ParseResult.Partial` with reasons when it uses an
exception above. `valueOrNull()` explicitly accepts partial values.
`getOrThrow()` and `getOrNull()` require complete results. Discard callback
output on failure. Cancellation propagates. A later strict query on the
same view still applies all strict checks.

For compressed layouts, buffered JVM, Android and Native sources pull
up to 4 KiB of compressed input at a time and charge each output block
of up to 1 KiB. Input budgeting still reserves the entire compressed
range. Browser and custom sources retain the streaming adapter.
See the [stream comparison](benchmarks/market/elf/README.md#prefix-and-evidence-comparison).

### Read a selected JVM or Android stream (0.2.7)

If a ZIP provider has already selected a record, pass its decoded stream
directly. This preserves the provider's choice for duplicate or renamed
entries. Use a fresh stream for each call. Both queries borrow the stream
and run on the caller's thread. The caller closes it with `use`.

```kotlin
val layout = zip.getInputStream(entry).use { input ->
    Elf.layoutEvidence(input, entry.size)
}
val detail = zip.getInputStream(entry).use { input ->
    Elf.withDetails(input, entry.size.takeIf { it >= 0 }, temporaryDirectory = privateDir) { view ->
        view.recoverNeeded().flatMap { names ->
            view.recoverSymbols(visitor = visitor).map { summary -> names to summary }
        }
    }
}
```

The layout query needs the decoded length. A negative size returns
`UNSUPPORTED` before the first read. The query retains only the requested
prefix, capped by `maxBufferBytes`, and never validates the tail or CRC.
A stored ZIP offset cannot be inferred from an input stream.

The detail query consumes the entire stream. Pass `null` for unknown
length. A known length must match exactly. The input must end at the
record boundary. At the limit a single extra byte may be consumed to
check EOF. Excess bytes never reach the parser. Both `inputBytes` and
`outputBytes` limit decoded stream data. Supply a private directory to
allow more than the smaller of 1 MiB and `maxBufferBytes`. Larger known
inputs go straight to a fresh file. Unknown lengths spill after the
threshold. Without a directory the query reports `BUDGET`. The reader
closes the file and attempts deletion on success, failure and cancellation.
Staged reads use the same independent page budget as standalone files.
ZIP integrity checks remain the stream provider's responsibility.

Both stream queries and the `File` and `ByteArray` forms of `withDetails`
accept a `checkCancelled` callback. It can throw `CancellationException`
during table walks and between copy blocks of at most 4 KiB. An in-flight
blocking read must return before the next check. A zero-byte bulk read
falls back to a single-byte read. Retry a failed stream with a fresh
input. Within a live view each query gets its own cursor and limits.

### Reuse a bounded ELF input

```kotlin
val detail = apk.withElfDetails(entry) { view ->
    view.needed().flatMap { raw ->
        view.visitSymbols { true }.map { summary ->
            raw.map { it.decodeToString() } to summary
        }
    }
}
```

Use `Elf.withDetails(bytes)` to borrow an array. Local targets also accept
a path string for `withDetails`, `layout`, `recoverLayout`, `needed` and
`visitSymbols`. JVM and Android additionally accept `java.io.File`.
Use the view sequentially inside the block. It shares the header and
input, and becomes invalid when the block exits. Files use 4 KiB pages
with a cache of up to 1,024 pages. Stored entries use the archive cache.
A compressed entry in `withElfDetails` inflates once into memory within
`maxBufferBytes`.

For larger compressed entries on local targets, choose a fresh path in
a private directory. The following JVM example uses a 1 MiB policy.
The caller must remove the file even if writing or parsing fails.
Staging checks the full entry's size and CRC. File queries have a
separate input budget. No query creates temporary storage implicitly.

```kotlin
val result = if (entry.isStored || entry.size <= 1024 * 1024) {
    apk.withElfDetails(entry) { it.needed() }
} else {
    val dir = java.nio.file.Files.createTempDirectory("elf").toFile()
    try {
        val file = java.io.File(dir, "library")
        apk.stageElf(entry, file).flatMap { Elf.needed(file) }
    } finally {
        dir.deleteRecursively()
    }
}
```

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
    println(dex.stringsWithPrefix("~~R8", maxChars = 16384).getOrThrow())
    dex.visitClassIntArrays("Lkotlin/Metadata;", "mv") { owner, version ->
        println(owner to version.toList())
    }.getOrThrow()
}
```

`visitClassIntArrays` visits direct `VALUE_INT` elements in order. You can
keep the returned array. Missing fields and non-array values produce no
callback. Check the result even if you received some values.

If you already have a `RandomAccessSource` for a raw DEX file, use
`Dex.openStrings` to look up strings without loading the whole file.
Keep the source open and unchanged until the view closes. The caller
owns the source. For DEX 041, pass `headerOffset` to select a logical file.

```kotlin
Dex.openStrings(source, inputBytes = 64L * 1024).getOrThrow().use { strings ->
    val id = strings.findString("Lkotlin/Metadata;").getOrThrow()
    println(id)
}
```

`inputBytes` covers the header and each requested range, including failed
reads. If you already have a `DexView`, use `dex.strings` to share its
cache and limits. Closing either view closes both.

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

Group-only queries can stop once every group has a match. Adding an
annotation or string-prefix projection requires visiting every DEX.
Keep early-exit searches separate when the caller only needs a yes or no.

For progress, `view.scan(plan) { ordinal, total -> ... }` reports the
zero-based ordinal before each visited class. A prefilter, index or early
exit can skip classes. If a damaged DEX may have duplicate or unsorted
IDs, use `view.scan(plan, resolveAtUse = true)` to resolve class filters
at the operand. Separate pool lookups still assume sorted strings.

- `visitDexFiles` lends one view at a time and closes it after the callback.
  The default scope accepts `classes.dex` and root names numbered from
  `classes2.dex` without leading zeros. `DexEntryScope.INCLUDING_NESTED`
  matches a final path segment of `classes`, zero or more digits and
  `.dex`, including `assets/classes1.dex`. It does not open nested archives.
- `visitDexClasses` reads class descriptors without retaining the whole DEX.
  Deflated entries use a bounded offset table and emit in descriptor byte
  order with original class ordinals. Return `DexFileVisit.STOP` to end
  the traversal early. This skips the remaining output and its CRC check.
  Use `visitDexFiles` for random-access layouts such as compressed
  multi-header DEX 041 containers.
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

All targets, including the Swift framework and browser SDK, use the Kotlin
parsers in `kapk`. Platform adapters provide file access and decompression.

```mermaid
flowchart TB
    accTitle: How kapk reads an APK
    accDescr: Each open archive has one read session. The ZIP directory gives access to selected APKs, binary XML, resources, DEX and ELF.
    Local["Android, JVM and Native<br/>Files via Okio"]
    Web["Browser JS and Wasm<br/>File or Blob slices"]
    Memory["All targets<br/>Bytes or custom sources"]
    Local --> Session["ReadSession<br/>Pages and byte budgets"]
    Web --> Session
    Memory --> Session
    Session --> Zip["ZIP32 and ZIP64<br/>Scan or reuse the index"]
    Zip --> Archive["ApkArchive<br/>Offsets and signing blocks"]
    Archive --> Container["ApkContainer<br/>APKS or XAPK"]
    Container --> Set["ApkSet<br/>Base and splits"]
    Archive --> Entries["ZIP entry reads<br/>Optional libdeflate"]
    Entries --> XML["Binary XML<br/>AXML events"]
    Entries --> ARSC["ARSC<br/>Configurations"]
    Entries --> DEX["DexView<br/>Tables and code"]
    Entries --> ELF["Native libraries<br/>ELF segments"]
    XML --> Manifest["Manifest fields<br/>Bounded cache"]
    Manifest --> Values["ResourceResolver<br/>Labels, paths, aliases"]
    ARSC --> Values
    DEX --> Evidence["Batch queries<br/>Optional index"]

    classDef input fill:#e6f3f0,stroke:#327568,color:#123e39
    classDef core fill:#e9efff,stroke:#5069aa,color:#152f63
    classDef reader fill:#f4f5f7,stroke:#7b8492,color:#252d3a
    class Local,Web,Memory input
    class Session,Zip,Archive,Container,Set,Entries core
    class XML,ARSC,DEX,ELF,Manifest,Values,Evidence reader
```

`Apk.identity` reads only the manifest after locating the central directory.
For several queries, keep one `ApkArchive` open to reuse the index. Each
selected nested APK has its own index and shares the outer byte budget.
Each query reports whether its result is complete.

### ZIP entry reads

The core chooses a decoder before reading compressed input. Adding
[`kapk-libdeflate`](#optional-libdeflate) enables the accelerated path for
eligible whole entries when the workspace fits the remaining limits.

```mermaid
flowchart TB
    accTitle: How kapk reads a ZIP entry
    accDescr: Stored entries use direct reads. Eligible DEFLATED entries use the optional libdeflate decoder when available. All other DEFLATED entries use the platform decoder.
    Entry["ZIP entry"] -->|STORED| Stored["Bounded slice<br/>Direct reads"]
    Entry -->|DEFLATED| Choice{"Eligible read and<br/>add-on available?"}
    Choice -->|No| Platform["Platform decoder<br/>Inflater, zlib or browser API"]
    Choice -->|Yes| Addon["kapk-libdeflate<br/>JNI or C interop"]
    Stored --> Data["Entry bytes<br/>Size and CRC on full reads"]
    Platform --> Data
    Addon --> Data

    classDef core fill:#e9efff,stroke:#5069aa,color:#152f63
    classDef builtin fill:#f4f5f7,stroke:#7b8492,color:#252d3a
    classDef optional fill:#e6f3f0,stroke:#327568,color:#123e39
    class Entry,Choice,Data core
    class Stored,Platform builtin
    class Addon optional
```

Android and JVM use `Inflater` by default. Kotlin/Native uses zlib.
Browser JS and Wasm require `DecompressionStream("deflate-raw")`.
Prefix reads, streams, nested APKs and active JVM read-ahead stay on the
platform path. A prefix cannot establish the CRC of the whole entry.
A failed decode never triggers a second attempt with another decoder.

## Benchmarks

We measured the same four APKs on a Pixel 9a running Android 17 and a Mac
with an **Apple M2 Pro** chip. We used the same Mac for all macOS benchmarks
across OpenJDK 17, Kotlin/Native and headless Chrome.

The file cache was warm. Fresh reads include opening and closing the
archive. P50 is the median and P95 is the 95th percentile. Each row
represents one APK. A dash marks an unmeasured case.

**kapk 0.2.7**　[Partial ELF evidence and faster compressed layouts](benchmarks/market/elf/README.md#prefix-and-evidence-comparison)

**kapk 0.2.5**　[Compiled XML and ELF details](benchmarks/market/elf/README.md)

**kapk 0.2.4**　[ZIP queries and ELF layouts](#zip-queries-and-elf-layouts)

**libdeflate**　[DEX tables](#dex-table-scans-in-milliseconds)｜[Mixed scans](#mixed-dex-scans-in-milliseconds)｜[CPU and memory](#cpu-time-and-memory-on-pixel-9a)｜[Cancellation and size](#cancellation-and-package-size)

**Other tests**　[Fresh reads](#fresh-reads-in-milliseconds)｜[Native and web](#overview-on-native-and-web-targets)｜[Headers and classes](#dex-header-reads-and-class-enumeration)｜[Cache hits](#repeated-basic-reads)

### ZIP queries and ELF layouts

These paired tests use the 0.2.4 core library without libdeflate. Each fresh
query opens the file, scans one directory and closes the archive. The name
queries use `ApkOptions(selective = true)`. Each pair returns the same
ordered results. Times are in milliseconds.

**Find every `.so` path｜P50 (ms)**

| APK | Pixel 9a<br/>Predicate | Pixel 9a<br/>`entriesWithSuffix` | Apple M2 Pro｜JVM<br/>Predicate | Apple M2 Pro｜JVM<br/>`entriesWithSuffix` |
| --- | ---: | ---: | ---: | ---: |
| WeChat | 6.81 | 4.98 | 2.57 | 1.76 |
| QQ | 12.29 | 8.17 | 6.24 | 3.53 |
| Douyin | 14.67 | 10.28 | 3.41 | 1.93 |
| Bilibili | 8.34 | 5.27 | 1.87 | 0.92 |

On the initial selective scan, suffix lookup reduced P50 by 26.9–36.8%
on the Pixel and 31.4–50.4% on the Mac JVM. With a complete index,
neither path read any more file data. The shortcut took 5.6–7.3% less
time on the Pixel and about 0.04–0.09 ms more on the Mac JVM.

**ELF layout｜P50 (ms)**

| APK | Pixel 9a<br/>Full buffer | Pixel 9a<br/>`elfLayout` | Apple M2 Pro｜JVM<br/>Full buffer | Apple M2 Pro｜JVM<br/>`elfLayout` |
| --- | ---: | ---: | ---: | ---: |
| WeChat | 1250.76 | 28.14 | 1397.27 | 23.75 |
| QQ | 932.61 | 35.88 | 743.46 | 21.69 |
| Douyin | 944.15 | 41.97 | 1167.30 | 35.88 |
| Bilibili | 426.66 | 24.15 | 470.92 | 13.90 |

**ELF layout｜P95 (ms)**

| APK | Pixel 9a<br/>Full buffer | Pixel 9a<br/>`elfLayout` | Apple M2 Pro｜JVM<br/>Full buffer | Apple M2 Pro｜JVM<br/>`elfLayout` |
| --- | ---: | ---: | ---: | ---: |
| WeChat | 1284.04 | 28.76 | 1639.42 | 99.94 |
| QQ | 961.52 | 39.02 | 940.90 | 52.96 |
| Douyin | 1109.32 | 134.60 | 1346.71 | 63.13 |
| Bilibili | 450.61 | 24.40 | 606.83 | 24.07 |

Median layout time fell by 94.3–97.8% on the Pixel and 96.9–98.3% on the
Mac JVM. These savings apply to layout queries alone.

Both variants parse the same ELF headers and load segments. The baseline
buffers each compressed library in full. `elfLayout` stops once the
required headers are available. Both use paged reads for stored entries.
Of 777 paths ending in `.so`, 759 returned layouts and 18 reported invalid
data. Three valid layouts came from files with malformed ELF notes,
which the separate full `elf` query still rejects.

**ELF layout｜Peak process RSS (MiB)**

| APK | Pixel 9a<br/>Full buffer | Pixel 9a<br/>`elfLayout` |
| --- | ---: | ---: |
| WeChat | 353.9 | 177.3 |
| QQ | 324.3 | 180.5 |
| Douyin | 354.6 | 199.3 |
| Bilibili | 376.6 | 158.8 |

Each Pixel measurement uses a separate process for three scans. RSS
includes the runtime. The compressed input budget still reserves complete
ranges even when the decoder reads only a prefix.

<details>
<summary>Other entry queries, index reuse and memory</summary>

**Find paths under `assets/`｜P50 (ms)**

| APK | Pixel 9a<br/>Predicate | Pixel 9a<br/>`entriesWithPrefix` | Apple M2 Pro｜JVM<br/>Predicate | Apple M2 Pro｜JVM<br/>`entriesWithPrefix` |
| --- | ---: | ---: | ---: | ---: |
| WeChat | 7.11 | 4.86 | 2.62 | 2.41 |
| QQ | 12.33 | 7.49 | 6.79 | 5.90 |
| Douyin | 14.59 | 9.97 | 3.49 | 2.02 |
| Bilibili | 8.35 | 6.04 | 1.96 | 1.29 |

**Find `.so` paths under `lib/`｜P50 (ms)**

| APK | Pixel 9a<br/>Predicate | Pixel 9a<br/>Prefix + suffix | Apple M2 Pro｜JVM<br/>Predicate | Apple M2 Pro｜JVM<br/>Prefix + suffix |
| --- | ---: | ---: | ---: | ---: |
| WeChat | 7.11 | 4.52 | 2.67 | 1.54 |
| QQ | 12.30 | 6.83 | 3.62 | 1.64 |
| Douyin | 14.89 | 8.97 | 3.38 | 1.87 |
| Bilibili | 7.87 | 4.25 | 1.99 | 0.89 |

**Read 12 bytes from each SO｜P50 (ms)**

| APK | Pixel 9a<br/>`InputStream` | Pixel 9a<br/>`readEntryPrefix` | Apple M2 Pro｜JVM<br/>`InputStream` | Apple M2 Pro｜JVM<br/>`readEntryPrefix` |
| --- | ---: | ---: | ---: | ---: |
| WeChat | 29.47 | 18.93 | 11.89 | 8.94 |
| QQ | 30.89 | 26.67 | 12.71 | 12.42 |
| Douyin | 39.47 | 31.67 | 14.95 | 13.81 |
| Bilibili | 20.27 | 17.67 | 9.09 | 8.82 |

**Select standard native libraries｜P50 (ms)**

| APK | Pixel 9a<br/>Predicate | Pixel 9a<br/>`nativeLibraryEntries` | Apple M2 Pro｜JVM<br/>Predicate | Apple M2 Pro｜JVM<br/>`nativeLibraryEntries` |
| --- | ---: | ---: | ---: | ---: |
| WeChat | 7.32 | 4.43 | 2.79 | 2.55 |
| QQ | 12.09 | 6.98 | 6.10 | 5.20 |
| Douyin | 15.56 | 9.61 | 3.98 | 2.29 |
| Bilibili | 8.36 | 4.61 | 2.29 | 1.12 |

**Resolve offsets of standard libraries｜P50 (ms)**

| APK | Pixel 9a<br/>Per entry | Pixel 9a<br/>`dataOffsets` | Apple M2 Pro｜JVM<br/>Per entry | Apple M2 Pro｜JVM<br/>`dataOffsets` |
| --- | ---: | ---: | ---: | ---: |
| WeChat | 6.52 | 6.31 | 1.72 | 2.21 |
| QQ | 9.22 | 10.32 | 3.37 | 3.08 |
| Douyin | 10.76 | 10.70 | 2.51 | 2.51 |
| Bilibili | 4.90 | 4.93 | 1.43 | 1.48 |

**Find SO paths on an existing index｜P50 (ms)**

| APK | Pixel 9a<br/>Predicate | Pixel 9a<br/>`entriesWithSuffix` | Apple M2 Pro｜JVM<br/>Predicate | Apple M2 Pro｜JVM<br/>`entriesWithSuffix` |
| --- | ---: | ---: | ---: | ---: |
| WeChat | 0.69 | 0.65 | 0.16 | 0.20 |
| QQ | 1.39 | 1.31 | 0.27 | 0.36 |
| Douyin | 1.59 | 1.47 | 0.37 | 0.45 |
| Bilibili | 0.85 | 0.80 | 0.21 | 0.25 |

**Read layouts on an existing index｜P50 (ms)**

| APK | Pixel 9a<br/>Full buffer | Pixel 9a<br/>`elfLayout` | Apple M2 Pro｜JVM<br/>Full buffer | Apple M2 Pro｜JVM<br/>`elfLayout` |
| --- | ---: | ---: | ---: | ---: |
| WeChat | 1259.32 | 22.71 | 1018.66 | 12.27 |
| QQ | 953.37 | 21.82 | 705.55 | 15.32 |
| Douyin | 928.30 | 26.66 | 780.78 | 15.12 |
| Bilibili | 424.81 | 16.22 | 380.39 | 8.89 |

**ELF layout｜Median cumulative allocation per scan (MiB)**

| APK | Pixel 9a<br/>Full buffer | Pixel 9a<br/>`elfLayout` | Apple M2 Pro｜JVM<br/>Full buffer | Apple M2 Pro｜JVM<br/>`elfLayout` |
| --- | ---: | ---: | ---: | ---: |
| WeChat | 355.6 | 24.3 | 354.1 | 25.1 |
| QQ | 262.3 | 26.5 | 261.7 | 27.8 |
| Douyin | 263.8 | 33.1 | 263.0 | 34.5 |
| Bilibili | 123.8 | 17.9 | 123.3 | 18.6 |

**ELF layout｜File bytes read (MiB)**

| APK | Pixel 9a<br/>Full buffer | Pixel 9a<br/>`elfLayout` | Apple M2 Pro｜JVM<br/>Full buffer | Apple M2 Pro｜JVM<br/>`elfLayout` |
| --- | ---: | ---: | ---: | ---: |
| WeChat | 129.15 | 13.16 | 129.15 | 13.16 |
| QQ | 89.86 | 12.30 | 89.86 | 12.30 |
| Douyin | 98.18 | 15.09 | 98.18 | 15.09 |
| Bilibili | 53.38 | 8.60 | 53.38 | 8.60 |

**ELF layout｜Inflated output (MiB)**

| APK | Pixel 9a<br/>Full buffer | Pixel 9a<br/>`elfLayout` | Apple M2 Pro｜JVM<br/>Full buffer | Apple M2 Pro｜JVM<br/>`elfLayout` |
| --- | ---: | ---: | ---: | ---: |
| WeChat | 336.32 | 1.58 | 336.32 | 1.58 |
| QQ | 241.05 | 1.48 | 241.05 | 1.48 |
| Douyin | 238.88 | 1.85 | 238.88 | 1.85 |
| Bilibili | 109.16 | 0.97 | 109.16 | 0.97 |

</details>

Batch offsets simplify collecting records. The timings vary by APK and
runtime. See [all paired results](benchmarks/market/entry-queries.csv)
and the [measurement method](benchmarks/market/README.md#entry-queries-and-elf-layout).

### Full DEX scans with libdeflate

We measured serial scans with both decoders in the same kapk 0.2.3 build.
**System** uses the platform decoder. **libdeflate** uses the
[optional add-on](#optional-libdeflate) for eligible entries. Both paths
open the archive, read the directory, inflate every root DEX, check size
and CRC, run the query and close the archive. All 154 DEX files matched
byte for byte. The add-on handled 152 of them. Two Bilibili entries were
below the 1 MiB threshold.

Times are rounded to the nearest millisecond. The reduction compares
unrounded medians. For each APK and query, we ran 15 pairs on Android
and 9 on each Mac runtime. We measured both the desktop JVM and Kotlin/Native
on the same Apple M2 Pro Mac.

#### DEX table scans in milliseconds

The query checks a class definition, a pool string and D8/R8 build markers.

![DEX table scan · System vs. libdeflate median time](benchmarks/libdeflate/charts/table.svg)

<details>
<summary>Show detailed timings by platform</summary>

**Median time (P50, ms)**

| Platform | Decoder | WeChat | QQ | Douyin | Bilibili |
| --- | --- | ---: | ---: | ---: | ---: |
| Pixel 9a · Android | System | 631 | 1,359 | 1,477 | 956 |
| Pixel 9a · Android | libdeflate | 381 | 774 | 892 | 577 |
| M2 Pro · macOS JVM | System | 639 | 1,406 | 1,514 | 985 |
| M2 Pro · macOS JVM | libdeflate | 281 | 619 | 678 | 445 |
| M2 Pro · macOS Native | System | 339 | 694 | 764 | 545 |
| M2 Pro · macOS Native | libdeflate | 269 | 535 | 610 | 430 |

**Tail latency (P95, ms)**

| Platform | Decoder | WeChat | QQ | Douyin | Bilibili |
| --- | --- | ---: | ---: | ---: | ---: |
| Pixel 9a · Android | System | 644 | 1,384 | 1,492 | 975 |
| Pixel 9a · Android | libdeflate | 393 | 790 | 908 | 597 |
| M2 Pro · macOS JVM | System | 662 | 1,443 | 1,531 | 993 |
| M2 Pro · macOS JVM | libdeflate | 292 | 677 | 700 | 559 |
| M2 Pro · macOS Native | System | 380 | 700 | 768 | 677 |
| M2 Pro · macOS Native | libdeflate | 328 | 542 | 623 | 447 |

**Reduction in median time**

| Platform | WeChat | QQ | Douyin | Bilibili |
| --- | ---: | ---: | ---: | ---: |
| Pixel 9a · Android | 39.7% | 43.0% | 39.6% | 39.6% |
| M2 Pro · macOS JVM | 56.1% | 56.0% | 55.3% | 54.8% |
| M2 Pro · macOS Native | 20.8% | 22.8% | 20.2% | 21.0% |

</details>

#### Mixed DEX scans in milliseconds

The query reads Kotlin metadata, checks class prefixes and build markers,
and inspects string and method operands. On the Pixel, Bilibili took
29.2% less time at P50. A separate 21-pair repeat reversed the starting
order and measured a 31.8% reduction.

![Mixed DEX scan · System vs. libdeflate median time](benchmarks/libdeflate/charts/mixed.svg)

<details>
<summary>Show detailed timings by platform</summary>

**Median time (P50, ms)**

| Platform | Decoder | WeChat | QQ | Douyin | Bilibili | Bilibili<br/>(repeat) |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| Pixel 9a · Android | System | 711 | 2,095 | 1,612 | 1,239 | 1,145 |
| Pixel 9a · Android | libdeflate | 483 | 1,398 | 1,041 | 877 | 781 |
| M2 Pro · macOS JVM | System | 668 | 1,454 | 1,556 | 1,044 | — |
| M2 Pro · macOS JVM | libdeflate | 311 | 702 | 720 | 506 | — |
| M2 Pro · macOS Native | System | 396 | 1,115 | 877 | 730 | — |
| M2 Pro · macOS Native | libdeflate | 330 | 911 | 741 | 627 | — |

**Tail latency (P95, ms)**

| Platform | Decoder | WeChat | QQ | Douyin | Bilibili | Bilibili<br/>(repeat) |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| Pixel 9a · Android | System | 722 | 2,844 | 1,634 | 2,588 | 1,327 |
| Pixel 9a · Android | libdeflate | 493 | 1,790 | 1,065 | 1,579 | 795 |
| M2 Pro · macOS JVM | System | 688 | 1,463 | 1,561 | 1,069 | — |
| M2 Pro · macOS JVM | libdeflate | 320 | 709 | 727 | 513 | — |
| M2 Pro · macOS Native | System | 408 | 1,580 | 1,466 | 811 | — |
| M2 Pro · macOS Native | libdeflate | 346 | 1,585 | 1,001 | 762 | — |

**Reduction in median time**

| Platform | WeChat | QQ | Douyin | Bilibili | Bilibili<br/>(repeat) |
| --- | ---: | ---: | ---: | ---: | ---: |
| Pixel 9a · Android | 32.0% | 33.3% | 35.5% | 29.2% | 31.8% |
| M2 Pro · macOS JVM | 53.4% | 51.7% | 53.7% | 51.5% | — |
| M2 Pro · macOS Native | 16.6% | 18.3% | 15.5% | 14.2% | — |

</details>

#### CPU time and memory on Pixel 9a

The tables below cover the first Android runs. The paired Mac runs recorded latency only. Each memory figure uses MiB.

**Median process CPU time per scan (ms)**

| APK | DEX table<br/>System | DEX table<br/>libdeflate | Mixed<br/>System | Mixed<br/>libdeflate |
| --- | ---: | ---: | ---: | ---: |
| WeChat | 633 | 382 | 818 | 497 |
| QQ | 1,380 | 777 | 2,549 | 1,748 |
| Douyin | 1,482 | 899 | 1,705 | 1,058 |
| Bilibili | 969 | 576 | 1,331 | 1,001 |

**Peak resident memory (RSS, MiB)**

| APK | DEX table<br/>System | DEX table<br/>libdeflate | Mixed<br/>System | Mixed<br/>libdeflate |
| --- | ---: | ---: | ---: | ---: |
| WeChat | 174.35 | 186.37 | 319.26 | 358.20 |
| QQ | 196.68 | 201.11 | 375.73 | 376.45 |
| Douyin | 206.52 | 207.00 | 334.41 | 340.58 |
| Bilibili | 183.19 | 191.29 | 285.81 | 300.56 |

We ran three scans in a fresh process for each configuration and read the high-water mark from `VmHWM`. The largest increase was 38.9 MiB for the WeChat mixed scan.

**Process memory after three scans (PSS, MiB)**

| APK | DEX table<br/>System | DEX table<br/>libdeflate | Mixed<br/>System | Mixed<br/>libdeflate |
| --- | ---: | ---: | ---: | ---: |
| WeChat | 99.44 | 111.46 | 98.92 | 283.81 |
| QQ | 121.95 | 126.30 | 147.61 | 212.11 |
| Douyin | 131.70 | 132.34 | 137.71 | 142.14 |
| Bilibili | 108.71 | 116.24 | 117.69 | 119.85 |

PSS divides shared pages among processes. This single reading after the third scan depends on when garbage collection ran.

**Median cumulative allocation per scan (MiB)**

| APK | DEX table<br/>System | DEX table<br/>libdeflate | Mixed<br/>System | Mixed<br/>libdeflate |
| --- | ---: | ---: | ---: | ---: |
| WeChat | 20.82 | 24.73 | 77.75 | 81.63 |
| QQ | 28.25 | 29.65 | 246.39 | 247.80 |
| Douyin | 30.30 | 30.52 | 97.31 | 97.50 |
| Bilibili | 23.70 | 26.13 | 74.01 | 76.48 |

ART counts all managed allocations during a scan, including objects it later reclaims. The add-on increased median allocation by 0.2–3.9 MiB.

#### Cancellation and package size

Across 100 cancellations observed in JNI, median time to exit was 0.76 ms and
P95 was 2.07 ms. The arm64 library was 15,448 bytes. The universal
four-ABI sample APK grew by 110,898 bytes including packaging and alignment.

See the [paired CSV](benchmarks/market/libdeflate.csv) for precise timings,
CPU time and memory, the [test method](benchmarks/market/README.md#optional-libdeflate)
for reproduction and the [R8 comparison](benchmarks/README.md#r8-size-for-the-same-consumer)
for core-only costs. The earlier comparisons below use the platform backends.

### Entry reads and XML decoding

Each table isolates one operation and compares **P50 in milliseconds**
before and after the change. The browser DEX measurements include
decompression and CRC verification. Manifest parsing starts with
uncompressed entry bytes. These reductions do not add up to a single
APK scan time.

<details>
<summary>Entry reads, CRC32 and manifest parsing (6 tables)</summary>

**Read all of `resources.arsc`**

| APK | Pixel 9a<br/>Before | Pixel 9a<br/>After |
| --- | ---: | ---: |
| WeChat | 11.03 | 5.97 |
| QQ | 16.12 | 8.99 |
| Douyin | 21.28 | 12.22 |
| Bilibili | 47.42 | 25.70 |

**Read the largest stored asset**

| APK | Pixel 9a<br/>Before | Pixel 9a<br/>After |
| --- | ---: | ---: |
| WeChat | 5.46 | 3.04 |
| QQ | 19.13 | 11.11 |
| Douyin | 2.75 | 1.53 |
| Bilibili | 1.85 | 1.15 |

**Stream the primary DEX to EOF**

| APK | Pixel 9a<br/>Before | Pixel 9a<br/>After |
| --- | ---: | ---: |
| WeChat | 31.59 | 27.41 |
| QQ | 41.23 | 33.50 |
| Douyin | 26.22 | 22.71 |
| Bilibili | 39.94 | 35.70 |

**Copy DEX output directly**

| APK | Chrome JS<br/>Before | Chrome JS<br/>After | Chrome Wasm<br/>Before | Chrome Wasm<br/>After |
| --- | ---: | ---: | ---: | ---: |
| WeChat | 42.90 | 32.00 | 128.10 | 102.30 |
| QQ | 49.10 | 39.10 | 152.60 | 119.50 |
| Douyin | 34.20 | 26.70 | 112.80 | 88.20 |
| Bilibili | 48.80 | 39.20 | 147.80 | 121.30 |

**Process eight bytes per CRC32 step**

| APK | Chrome JS<br/>Before | Chrome JS<br/>After |
| --- | ---: | ---: |
| WeChat | 83.30 | 31.50 |
| QQ | 101.80 | 39.80 |
| Douyin | 73.20 | 30.20 |
| Bilibili | 97.20 | 38.50 |

**Parse the full manifest**

| APK | Chrome JS<br/>Before | Chrome JS<br/>After | Apple M2 Pro｜Native Release<br/>Before | Apple M2 Pro｜Native Release<br/>After |
| --- | ---: | ---: | ---: | ---: |
| WeChat | 6.40 | 5.40 | 4.36 | 4.07 |
| QQ | 4.40 | 3.80 | 2.64 | 2.27 |
| Douyin | 7.10 | 6.20 | 6.97 | 6.22 |
| Bilibili | 3.80 | 3.30 | 2.46 | 1.80 |

</details>

Reading complete stored entries cut median cumulative allocation by
about half on Android and JVM. This affects extraction. Sparse resource
queries continue to read only the pages they need. For the Pixel stream
test, median allocation fell another 87.6–90.6% relative to the previous
reader with a reusable output block.

JS and Wasm both copy browser output directly for complete Blob reads.
Only JS uses slicing-by-eight CRC32. The XML string pool uses a platform
decoder on JS and a bulk copy on Native. The platform UTF-16 trials on
Android and JVM increased full manifest time on all four inputs.

See the [paired measurements](benchmarks/market/entry-paths.csv) and
[test methods](benchmarks/market/README.md#entry-reads-and-xml-decoding)
for P95, allocation counters, repeat runs and rejected variants.

### Platform changes on the primary DEX

Each table compares **P50 in milliseconds** for one operation on
`classes.dex`, excluding archive opening and entry lookup. The Native
tests used a macOS arm64 Release build on Apple M2 Pro. The Android
tests ran on the Pixel 9a. Each change has its own baseline.

<details>
<summary>Streaming, inflation, class traversal and LZ4 (6 tables)</summary>

**Stream with zlib CRC32**

| APK | Apple M2 Pro｜Native Release<br/>Before | Apple M2 Pro｜Native Release<br/>After |
| --- | ---: | ---: |
| WeChat | 40.11 | 18.88 |
| QQ | 49.89 | 26.79 |
| Douyin | 34.09 | 15.63 |
| Bilibili | 47.63 | 23.09 |

**Inflate directly into the result**

| APK | Apple M2 Pro｜Native Release<br/>Before | Apple M2 Pro｜Native Release<br/>After |
| --- | ---: | ---: |
| WeChat | 19.12 | 13.92 |
| QQ | 25.74 | 18.20 |
| Douyin | 16.83 | 11.16 |
| Bilibili | 24.48 | 18.25 |

**Visit all class descriptors**

| APK | Apple M2 Pro｜Native Release<br/>Before | Apple M2 Pro｜Native Release<br/>After |
| --- | ---: | ---: |
| WeChat | 23.33 | 19.45 |
| QQ | 26.57 | 19.95 |
| Douyin | 19.48 | 14.59 |
| Bilibili | 27.07 | 22.64 |

**Read an `InputStream` to EOF**

| APK | Pixel 9a<br/>Before | Pixel 9a<br/>After |
| --- | ---: | ---: |
| WeChat | 56.91 | 35.83 |
| QQ | 60.75 | 54.47 |
| Douyin | 37.55 | 30.09 |
| Bilibili | 71.67 | 49.61 |

**Decode a raw LZ4 block**

| APK | Pixel 9a<br/>Before | Pixel 9a<br/>After |
| --- | ---: | ---: |
| WeChat | 48.80 | 33.85 |
| QQ | 59.23 | 42.60 |
| Douyin | 41.39 | 33.72 |
| Bilibili | 58.79 | 38.30 |

**Extract 4 KiB from the middle**

| APK | Pixel 9a<br/>Before | Pixel 9a<br/>After |
| --- | ---: | ---: |
| WeChat | 49.00 | 36.51 |
| QQ | 58.48 | 46.31 |
| Douyin | 43.01 | 35.12 |
| Bilibili | 57.08 | 41.35 |

</details>

Reusing the pull reader's output block reduced median cumulative allocation
by 91.0–91.4% on Android and 84.9–85.3% on the JVM. JVM median time fell
by 0.6–5.3% in the first run. Douyin JVM P95 rose in all three
[runs](benchmarks/market/README.md#platform-measurements).
The LZ4 inputs were made by compressing the original DEX
bytes with liblz4. The APK entries themselves use DEFLATE.

We also tried the JVM two-buffer DEX reader on Android. Across all
154 root DEX files, each APK took longer at the median. We kept the
serial Android implementation.

**DEX table query on Pixel 9a (s)**

| APK | Serial<br/>P50 | Serial<br/>P95 | Two-buffer trial<br/>P50 | Two-buffer trial<br/>P95 |
| --- | ---: | ---: | ---: | ---: |
| WeChat | 0.69 | 0.73 | 0.70 | 0.90 |
| QQ | 1.43 | 1.85 | 1.60 | 2.03 |
| Douyin | 1.60 | 3.12 | 1.97 | 2.19 |
| Bilibili | 1.03 | 2.17 | 1.33 | 1.60 |

See [measurement methods](benchmarks/market/README.md#platform-measurements),
[operation timings and allocations](benchmarks/market/platform.csv)
and [Android read-ahead results](benchmarks/market/android-read-ahead.csv).
The broader benchmarks below were recorded separately at `831bcac`
or earlier.

### Fresh reads in milliseconds

Identity, Basic and Full select manifest fields. Indexed and Overview
return the same Basic manifest, entry count, DEX headers, native library
offsets, signing indicators, locales and default label. Indexed builds
the full ZIP index. Overview keeps only the candidates for this query.
Each operation had 7 warmups and 31 samples.

**Identity**

| APK | Pixel 9a<br/>P50 | Pixel 9a<br/>P95 | Apple M2 Pro｜JVM<br/>P50 | Apple M2 Pro｜JVM<br/>P95 |
| --- | ---: | ---: | ---: | ---: |
| WeChat 8.0.81 | 9.63 | 13.19 | 1.78 | 1.86 |
| QQ 9.5.0 | 9.10 | 13.41 | 1.88 | 2.11 |
| Douyin 41.7.0 | 13.98 | 21.02 | 2.80 | 3.03 |
| Bilibili 9.24.0 | 6.74 | 9.88 | 1.39 | 1.68 |

**Basic**

| APK | Pixel 9a<br/>P50 | Pixel 9a<br/>P95 | Apple M2 Pro｜JVM<br/>P50 | Apple M2 Pro｜JVM<br/>P95 |
| --- | ---: | ---: | ---: | ---: |
| WeChat 8.0.81 | 10.12 | 13.37 | 1.79 | 1.87 |
| QQ 9.5.0 | 9.22 | 16.09 | 1.91 | 2.19 |
| Douyin 41.7.0 | 14.45 | 22.82 | 2.77 | 3.47 |
| Bilibili 9.24.0 | 7.91 | 12.51 | 1.39 | 1.60 |

**Full**

| APK | Pixel 9a<br/>P50 | Pixel 9a<br/>P95 | Apple M2 Pro｜JVM<br/>P50 | Apple M2 Pro｜JVM<br/>P95 |
| --- | ---: | ---: | ---: | ---: |
| WeChat 8.0.81 | 15.67 | 30.88 | 2.73 | 5.09 |
| QQ 9.5.0 | 10.76 | 15.90 | 2.64 | 3.06 |
| Douyin 41.7.0 | 19.81 | 33.28 | 3.90 | 4.47 |
| Bilibili 9.24.0 | 9.77 | 11.82 | 1.97 | 3.05 |

**Indexed overview**

| APK | Pixel 9a<br/>P50 | Pixel 9a<br/>P95 | Apple M2 Pro｜JVM<br/>P50 | Apple M2 Pro｜JVM<br/>P95 |
| --- | ---: | ---: | ---: | ---: |
| WeChat 8.0.81 | 29.15 | 42.28 | 5.18 | 5.88 |
| QQ 9.5.0 | 33.61 | 51.98 | 9.30 | 11.19 |
| Douyin 41.7.0 | 47.16 | 120.31 | 10.35 | 13.02 |
| Bilibili 9.24.0 | 26.29 | 45.15 | 6.78 | 8.79 |

**Single-pass overview**

| APK | Pixel 9a<br/>P50 | Pixel 9a<br/>P95 | Apple M2 Pro｜JVM<br/>P50 | Apple M2 Pro｜JVM<br/>P95 |
| --- | ---: | ---: | ---: | ---: |
| WeChat 8.0.81 | 20.38 | 28.66 | 3.37 | 5.75 |
| QQ 9.5.0 | 20.73 | 28.76 | 5.39 | 5.91 |
| Douyin 41.7.0 | 29.62 | 36.92 | 5.94 | 7.67 |
| Bilibili 9.24.0 | 18.31 | 29.43 | 3.94 | 4.51 |

Compared with the indexed query in the same build, `Apk.overview` used
30.1% to 38.3% less time on the Pixel and 34.8% to 42.6% less time
on the desktop JVM. The ranges cover the four median timings.

### Overview on Native and web targets

We also measured Kotlin/Native on macOS and JS and Wasm in headless
Chrome 159. Times are in milliseconds after 4 warmups and 21 samples.
The browser opened a local Blob before timing began.

| APK | Apple M2 Pro｜Native<br/>P50 | Apple M2 Pro｜Native<br/>P95 | Chrome JS<br/>P50 | Chrome JS<br/>P95 | Chrome Wasm<br/>P50 | Chrome Wasm<br/>P95 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| WeChat | 62.38 | 63.42 | 79.20 | 111.80 | 113.20 | 344.40 |
| QQ | 91.40 | 103.06 | 98.40 | 113.40 | 198.00 | 408.50 |
| Douyin | 117.75 | 126.37 | 130.60 | 152.00 | 145.20 | 161.30 |
| Bilibili | 63.49 | 66.02 | 85.40 | 123.30 | 90.10 | 98.60 |

We ran the browser tests again in reverse APK order. WeChat overview
P95 fell to 78.0 ms on JS and 91.2 ms on Wasm. QQ Wasm P95 fell to
108.1 ms. The table retains the first run. The two runs do not establish
why those samples were slower.

See the [portable comparison](benchmarks/market/README.md#native-and-browser-overviews)
for the indexed timings and build configurations.

### DEX table queries in seconds

The batch checks a class definition, a pool string and D8/R8 prefixes
across every root DEX. It does not walk method bodies. Every root DEX
in these inputs uses DEFLATE. The cumulative output budget was 512 MiB
for this batch. The fresh archive queries used the default byte budgets.
Each variant had 3 warmups and 21 samples. The
[system and libdeflate comparison](#dex-table-scans-in-milliseconds)
uses a separate set of paired runs.

**Root DEX input sizes**

| APK | DEX files | Inflated size (MiB) |
| --- | ---: | ---: |
| WeChat | 18 | 183.43 |
| QQ | 43 | 430.72 |
| Douyin | 54 | 454.38 |
| Bilibili | 39 | 322.77 |

**Scan time (s)**

| APK | Pixel 9a<br/>Serial<br/>P50 | Pixel 9a<br/>Serial<br/>P95 | Apple M2 Pro<br/>JVM｜Serial<br/>P50 | Apple M2 Pro<br/>JVM｜Serial<br/>P95 | Apple M2 Pro<br/>JVM｜Two workers<br/>P50 | Apple M2 Pro<br/>JVM｜Two workers<br/>P95 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| WeChat | 0.60 | 0.61 | 0.63 | 0.64 | 0.35 | 0.36 |
| QQ | 1.36 | 1.38 | 1.36 | 1.40 | 0.73 | 0.74 |
| Douyin | 1.60 | 3.50 | 1.53 | 1.56 | 0.81 | 0.83 |
| Bilibili | 1.14 | 1.26 | 1.01 | 1.03 | 0.56 | 0.56 |

Compared with serial reads in the same run, desktop JVM read-ahead used
44.7% to 47.1% less time across the four median timings. It uses a second
output buffer. Android uses the serial path.

The Pixel recorded a Douyin P95 of 3.50 s. A separate run on the same
file and build measured 1.45 s at P50 and 1.47 s at P95.

### Mixed DEX queries in seconds

This serial query reads Kotlin metadata, examines class prefixes and
build markers, and checks string and method operands. A pass over all
four APKs visited 1,916,310 instructions. Each runtime had 3 warmups
and 11 samples with a 512 MiB output budget. P95 is the slowest sample.
See the [paired mixed scans](#mixed-dex-scans-in-milliseconds) for
system and libdeflate timings in the same build.

**Scan time (s)**

| APK | Pixel 9a<br/>P50 | Pixel 9a<br/>P95 | Apple M2 Pro｜JVM<br/>P50 | Apple M2 Pro｜JVM<br/>P95 |
| --- | ---: | ---: | ---: | ---: |
| WeChat | 0.72 | 0.74 | 0.66 | 0.66 |
| QQ | 1.95 | 1.97 | 1.49 | 1.57 |
| Douyin | 1.94 | 2.54 | 1.59 | 1.59 |
| Bilibili | 1.40 | 2.72 | 1.06 | 1.07 |

**Median cumulative allocation per scan (MiB)**

| APK | Pixel 9a | Apple M2 Pro｜JVM |
| --- | ---: | ---: |
| WeChat | 83.9 | 67.4 |
| QQ | 264.1 | 188.6 |
| Douyin | 107.8 | 94.8 |
| Bilibili | 81.6 | 71.1 |

**Sampled heap growth (MiB)**

| APK | Pixel 9a | Apple M2 Pro｜JVM |
| --- | ---: | ---: |
| WeChat | 84.6 | 61.2 |
| QQ | 174.4 | 99.5 |
| Douyin | 66.9 | 71.6 |
| Bilibili | 81.7 | 46.7 |

Cumulative allocation counts bytes allocated during a scan and can
exceed the live heap size. In a separate pass, the sampler checked
managed heap growth every 2 ms and at completion. It can miss short
peaks. See the [mixed results](benchmarks/market/mixed.csv) for the
byte counters. These earlier runs used the platform decoders.

The [reverse-order run](benchmarks/market/repeat.csv) showed variation
in both directions. Bilibili P95 fell from 2.72 s to 1.24 s, while WeChat
P95 rose from 0.74 s to 1.09 s. The table shows the first run.

### DEX header reads and class enumeration

These Pixel 9a measurements use the same four APKs. Fresh index and
Selective scan each open a new archive. Existing index reuses an archive
after calling `entries()`. All three measure `dexFiles()`.

<details>
<summary>Header queries and class enumeration (5 tables)</summary>

**Fresh index (ms)**

| APK | Pixel 9a<br/>P50 | Pixel 9a<br/>P95 |
| --- | ---: | ---: |
| WeChat | 16.15 | 25.31 |
| QQ | 27.34 | 38.48 |
| Douyin | 26.19 | 32.46 |
| Bilibili | 17.00 | 24.48 |

**Selective scan (ms)**

| APK | Pixel 9a<br/>P50 | Pixel 9a<br/>P95 |
| --- | ---: | ---: |
| WeChat | 10.11 | 13.31 |
| QQ | 14.03 | 22.84 |
| Douyin | 15.89 | 18.36 |
| Bilibili | 8.97 | 12.33 |

**Existing index (ms)**

| APK | Pixel 9a<br/>P50 | Pixel 9a<br/>P95 |
| --- | ---: | ---: |
| WeChat | 2.33 | 3.78 |
| QQ | 4.71 | 6.34 |
| Douyin | 5.28 | 5.95 |
| Bilibili | 3.42 | 8.91 |

**Enumerate all classes (s)**

| APK | Pixel 9a<br/>P50 | Pixel 9a<br/>P95 |
| --- | ---: | ---: |
| WeChat | 0.66 | 0.68 |
| QQ | 1.50 | 1.52 |
| Douyin | 1.65 | 1.66 |
| Bilibili | 1.11 | 1.12 |

**Stop after 64 classes (ms)**

| APK | Pixel 9a<br/>P50 | Pixel 9a<br/>P95 |
| --- | ---: | ---: |
| WeChat | 32.39 | 37.96 |
| QQ | 28.34 | 37.38 |
| Douyin | 29.02 | 33.27 |
| Bilibili | 43.40 | 44.89 |

</details>

`visitDexClasses` returned 1,702,942 class descriptors in total. Before
timing, we hashed each DEX path and header offset once, followed by
each class ordinal and descriptor in order. The SHA-256 digests matched
the [earlier traversal](benchmarks/market/comparisons.md#dex-headers-and-class-enumeration).

The full traversal used 2 warmups and 9 samples per APK, so P95 is the
slowest observation. Header reads and early exits used
5 warmups and 21 samples. Stopping at 64 classes leaves the rest of
the current entry unchecked. See the [traversal CSV](benchmarks/market/traversal.csv)
for allocation and heap measurements.

### Earlier paired comparisons

These historical runs alternated each baseline and candidate in the
same test build. Each pair produced matching results. The fresh reads
and mixed queries above come from a separate run.

<details>
<summary>Earlier DEX and browser comparisons (3 tables)</summary>

**Mixed DEX scan｜P50 reduction**

| APK | Pixel 9a | Apple M2 Pro｜JVM |
| --- | ---: | ---: |
| WeChat | 15.0% | 2.1% |
| QQ | 26.2% | 3.4% |
| Douyin | 12.4% | 0.4% |
| Bilibili | 15.3% | -0.7% |

**Mixed DEX scan｜Median allocation reduction**

| APK | Pixel 9a | Apple M2 Pro｜JVM |
| --- | ---: | ---: |
| WeChat | 55.7% | 53.8% |
| QQ | 71.8% | 68.1% |
| Douyin | 58.1% | 53.9% |
| Bilibili | 75.4% | 71.0% |

**Blob overview｜P50 reduction**

| APK | Chrome JS | Chrome Wasm |
| --- | ---: | ---: |
| WeChat | 26.5% | 27.0% |
| QQ | 29.9% | 37.7% |
| Douyin | 28.6% | 35.0% |
| Bilibili | 28.6% | 38.3% |

A negative reduction means a longer median time. Browser allocation was not measured.

</details>

The DEX projection avoids temporary objects for unselected fields.
The browser batches small ZIP header reads, limits read-ahead during
DEX header probes and reduces copying across the browser boundary.
See the [paired measurements](benchmarks/market/comparisons.md) for
P50, P95, allocation, the exact query and measurement limits.

### Repeated Basic reads

Each path reuses an open archive and its ZIP index. A cache hit avoids
all additional reads and inflation. Uncached reads are in milliseconds
and cache hits are in microseconds. Each variant had 7 warmups and
31 samples.

**Uncached read (ms)**

| APK | Pixel 9a<br/>P50 | Pixel 9a<br/>P95 | Apple M2 Pro｜JVM<br/>P50 | Apple M2 Pro｜JVM<br/>P95 |
| --- | ---: | ---: | ---: | ---: |
| WeChat | 2.35 | 5.26 | 1.03 | 1.07 |
| QQ | 1.56 | 1.95 | 0.76 | 0.83 |
| Douyin | 2.37 | 4.05 | 1.17 | 1.29 |
| Bilibili | 1.48 | 2.10 | 0.69 | 0.78 |

**Cache hit (µs)**

| APK | Pixel 9a<br/>P50 | Pixel 9a<br/>P95 | Apple M2 Pro｜JVM<br/>P50 | Apple M2 Pro｜JVM<br/>P95 |
| --- | ---: | ---: | ---: | ---: |
| WeChat | 14.24 | 68.69 | 1.75 | 3.08 |
| QQ | 8.22 | 37.68 | 4.54 | 9.50 |
| Douyin | 10.09 | 29.30 | 2.83 | 16.88 |
| Bilibili | 7.08 | 30.96 | 2.96 | 9.88 |

The [benchmark guide](benchmarks/market/README.md) covers input hashes,
reproduction, memory use and the historical baseline.
The [CSV](benchmarks/market/results.csv) includes timings, byte counts
and allocation counters. The [R8 comparison](benchmarks/README.md#r8-size-for-the-same-consumer)
measures release code size separately.

## Scope

kapk reads files. It does not install, edit, repackage, or verify the
cryptographic signatures of APKs. The instruction reader extracts static references.
The library does not execute code from the archive.
