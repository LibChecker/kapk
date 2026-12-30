# kapk

[![GitHub Packages 0.2.3](https://img.shields.io/badge/GitHub_Packages-0.2.3-0969da?logo=github)](https://github.com/LibChecker/kapk/packages/3501384)
[![Maven publication](https://github.com/LibChecker/kapk/actions/workflows/publish.yml/badge.svg)](https://github.com/LibChecker/kapk/actions/workflows/publish.yml)

kapk is a read-only APK parser for Kotlin Multiplatform. Read a manifest,
resolve a resource, inspect a native library, or list DEX declarations
without installing the APK. A single open archive can serve all of these
queries with one ZIP32 or ZIP64 index.

The parser runs independently of Android framework services.

[Optional libdeflate](#optional-libdeflate) · [Architecture](#architecture) · [Benchmarks](#benchmarks) · [Kotlin examples](samples/consumer/src/commonMain/kotlin/Example.kt)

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
            implementation("io.github.libchecker:kapk:0.2.3")
        }
    }
}
```

For an Android or JVM module, use the same coordinate in `build.gradle.kts`.

```kotlin
dependencies {
    implementation("io.github.libchecker:kapk:0.2.3")
}
```

### Optional libdeflate

For workloads that read entire compressed DEX files, add this dependency
to the same block. Keep the versions aligned. Existing calls such as
`apk.scanDex(query)` and `apk.readEntry(name)` automatically use the
decoder when eligible. The core package alone ships no libdeflate binaries.

```kotlin
implementation("io.github.libchecker:kapk-libdeflate:0.2.3")
```

| Target | How the add-on works |
| --- | --- |
| Android API 26+ | The AAR includes arm64-v8a, armeabi-v7a, x86 and x86_64 libraries and R8 consumer rules. No app setup is required. |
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
kapk checkout to test local sources. Add `-PkapkVersion=0.2.3` to resolve
the published modules and `-PkapkAccelerated` to include the add-on.

## Choose an API

| Task | Kotlin entry point |
| --- | --- |
| Read one package identity | `Apk.identity(input)` |
| Read a file overview in one directory scan | `Apk.overview(input, locale = "fr")` |
| Run several queries on one index | `Apk.open(input).use { apk -> ... }` |
| Read selected splits in one scope | `Apk.withSet(input, device) { set -> ... }` |
| Decode a binary manifest supplied by another reader | `ApkManifest.read(xml)` |
| Visit a compiled XML resource of any root type | `BinaryXml.visit(xml) { event -> ... }` |
| Read root DEX headers without keeping a directory index | `Apk.open(input, ApkOptions(selective = true)).use { it.dexFiles() }` |
| Visit class definitions without buffering a whole DEX | `apk.visitDexClasses { file, ordinal, descriptor -> ... }` |
| Inspect DEX instructions and reference IDs | `apk.openDex()` or `Dex.tryOpen(bytes)` |

| Platform | Target | Inputs |
| --- | --- | --- |
| Android API 26+ and desktop JVM | Android, `jvm` | File path, byte array, custom source |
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

Use a JDK 17 toolchain, Android SDK Platform 36, Chrome, and an Android
device or emulator running API 26 or later. Set `ANDROID_HOME` to the SDK
directory and select a device from `adb devices`. The Apple tasks require
an Apple silicon Mac and Xcode. The iOS tests also need a simulator runtime.

Building the add-on from source also requires Python 3.12+, Git, curl,
Android NDK 27.0.12077973 for Android, and Zig 0.14.1 for Linux and Windows
cross-compilation, including the desktop JAR. Install the pinned Zig wheel
in a Python environment with
`python3 -m pip install --require-hashes --only-binary=:all: -r kapk-libdeflate/native/requirements.txt`
or set `KAPK_ZIG` to the Zig executable. The build downloads and verifies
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

`apk.entries()` builds the shared index in central directory order. Use
`apk.findEntries { it.name?.endsWith(".so") == true }` to keep only matching
entries. With `ApkOptions(selective = true)`, a filter can scan the directory
without building the index. A null name means decoding failed. `rawName()`
returns a copy of the original bytes.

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

We measured the same four APKs on a Pixel 9a running Android 17 and
an M2 Pro Mac running OpenJDK 17. Timings show **P50 / P95** unless marked otherwise.
The file cache was warm. Fresh reads include opening and closing the
archive.

### Full DEX scans with libdeflate

We measured serial scans with both decoders in the same kapk 0.2.3 build.
**System** uses the platform decoder. **libdeflate** uses the
[optional add-on](#optional-libdeflate) for eligible entries. Both paths
open the archive, read the directory, inflate every root DEX, check size
and CRC, run the query and close the archive. All 154 DEX files matched
byte for byte. The add-on handled 152 of them. Two Bilibili entries were
below the 1 MiB threshold.

Times are **P50 / P95 in milliseconds**, rounded to the nearest millisecond.
The reduction compares unrounded medians. For each APK and query, we ran
15 pairs on Android and 9 on each Mac runtime.

#### DEX table scans in milliseconds

The query checks a class definition, a pool string and D8/R8 build markers.

| Runtime | APK | System P50 / P95 | libdeflate P50 / P95 | P50 reduction |
| --- | --- | ---: | ---: | ---: |
| Pixel 9a | WeChat | 631 / 644 | 381 / 393 | 39.7% |
| Pixel 9a | QQ | 1,359 / 1,384 | 774 / 790 | 43.0% |
| Pixel 9a | Douyin | 1,477 / 1,492 | 892 / 908 | 39.6% |
| Pixel 9a | Bilibili | 956 / 975 | 577 / 597 | 39.6% |
| Mac JVM | WeChat | 639 / 662 | 281 / 292 | 56.1% |
| Mac JVM | QQ | 1,406 / 1,443 | 619 / 677 | 56.0% |
| Mac JVM | Douyin | 1,514 / 1,531 | 678 / 700 | 55.3% |
| Mac JVM | Bilibili | 985 / 993 | 445 / 559 | 54.8% |
| macOS Native | WeChat | 339 / 380 | 269 / 328 | 20.8% |
| macOS Native | QQ | 694 / 700 | 535 / 542 | 22.8% |
| macOS Native | Douyin | 764 / 768 | 610 / 623 | 20.2% |
| macOS Native | Bilibili | 545 / 677 | 430 / 447 | 21.0% |

#### Mixed DEX scans in milliseconds

The query reads Kotlin metadata, checks class prefixes and build markers,
and inspects string and method operands. On the Pixel, Bilibili fell just
short of a 30% reduction on the first run. The separate repeat used 21
pairs and reversed the starting order.

| Runtime | APK | System P50 / P95 | libdeflate P50 / P95 | P50 reduction |
| --- | --- | ---: | ---: | ---: |
| Pixel 9a | WeChat | 711 / 722 | 483 / 493 | 32.0% |
| Pixel 9a | QQ | 2,095 / 2,844 | 1,398 / 1,790 | 33.3% |
| Pixel 9a | Douyin | 1,612 / 1,634 | 1,041 / 1,065 | 35.5% |
| Pixel 9a | Bilibili | 1,239 / 2,588 | 877 / 1,579 | 29.2% |
| Pixel 9a | Bilibili (repeat) | 1,145 / 1,327 | 781 / 795 | 31.8% |
| Mac JVM | WeChat | 668 / 688 | 311 / 320 | 53.4% |
| Mac JVM | QQ | 1,454 / 1,463 | 702 / 709 | 51.7% |
| Mac JVM | Douyin | 1,556 / 1,561 | 720 / 727 | 53.7% |
| Mac JVM | Bilibili | 1,044 / 1,069 | 506 / 513 | 51.5% |
| macOS Native | WeChat | 396 / 408 | 330 / 346 | 16.6% |
| macOS Native | QQ | 1,115 / 1,580 | 911 / 1,585 | 18.3% |
| macOS Native | Douyin | 877 / 1,466 | 741 / 1,001 | 15.5% |
| macOS Native | Bilibili | 730 / 811 | 627 / 762 | 14.2% |

#### Memory, cancellation and package size

On the Pixel, the add-on increased median allocation by 0.2–3.9 MiB per
scan. In separate processes, peak RSS increased by 0.5–38.9 MiB. Across
100 cancellations observed in JNI, median time to exit was 0.76 ms and
P95 was 2.07 ms. The arm64 library was 15,448 bytes. The universal
four-ABI sample APK grew by 110,898 bytes including packaging and alignment.

See the [paired CSV](benchmarks/market/libdeflate.csv) for precise timings,
CPU time and memory, the [test method](benchmarks/market/README.md#optional-libdeflate)
for reproduction and the [R8 comparison](benchmarks/README.md#r8-size-for-the-same-consumer)
for core-only costs. The earlier comparisons below use the platform backends.

### Entry reads and XML decoding

The table shows **before → after P50 in milliseconds** for each change
on the four APKs. Each row isolates one operation. The browser DEX rows
include decompression and CRC verification. The manifest rows start
with uncompressed entry bytes. These reductions do not add up to a single
APK scan time.

| Runtime and operation | WeChat | QQ | Douyin | Bilibili |
| --- | ---: | ---: | ---: | ---: |
| Pixel · Read all of `resources.arsc` | 11.03 → 5.97 | 16.12 → 8.99 | 21.28 → 12.22 | 47.42 → 25.70 |
| Pixel · Read the largest stored asset | 5.46 → 3.04 | 19.13 → 11.11 | 2.75 → 1.53 | 1.85 → 1.15 |
| Pixel · Stream the primary DEX to EOF | 31.59 → 27.41 | 41.23 → 33.50 | 26.22 → 22.71 | 39.94 → 35.70 |
| Chrome JS · Copy DEX output directly | 42.90 → 32.00 | 49.10 → 39.10 | 34.20 → 26.70 | 48.80 → 39.20 |
| Chrome Wasm · Copy DEX output directly | 128.10 → 102.30 | 152.60 → 119.50 | 112.80 → 88.20 | 147.80 → 121.30 |
| Chrome JS · Process eight CRC bytes at a time | 83.30 → 31.50 | 101.80 → 39.80 | 73.20 → 30.20 | 97.20 → 38.50 |
| Chrome JS · Parse the full manifest | 6.40 → 5.40 | 4.40 → 3.80 | 7.10 → 6.20 | 3.80 → 3.30 |
| macOS Release · Parse the full manifest | 4.36 → 4.07 | 2.64 → 2.27 | 6.97 → 6.22 | 2.46 → 1.80 |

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

These paired measurements isolate one operation on `classes.dex` per APK.
Each cell shows **before → after P50 in milliseconds**. The first three
rows use macOS arm64 Release. The last three use the Pixel 9a. The
measurements exclude archive opening and entry lookup. Each change
has its own baseline, so the savings cannot be added together.

| Operation | WeChat | QQ | Douyin | Bilibili |
| --- | ---: | ---: | ---: | ---: |
| Stream with zlib CRC32 | 40.11 → 18.88 | 49.89 → 26.79 | 34.09 → 15.63 | 47.63 → 23.09 |
| Inflate directly into the result | 19.12 → 13.92 | 25.74 → 18.20 | 16.83 → 11.16 | 24.48 → 18.25 |
| Visit all class descriptors | 23.33 → 19.45 | 26.57 → 19.95 | 19.48 → 14.59 | 27.07 → 22.64 |
| Read an InputStream through EOF | 56.91 → 35.83 | 60.75 → 54.47 | 37.55 → 30.09 | 71.67 → 49.61 |
| Decode a raw LZ4 block | 48.80 → 33.85 | 59.23 → 42.60 | 41.39 → 33.72 | 58.79 → 38.30 |
| Extract 4 KiB from the middle | 49.00 → 36.51 | 58.48 → 46.31 | 43.01 → 35.12 | 57.08 → 41.35 |

Reusing the pull reader's output block reduced median cumulative allocation
by 91.0–91.4% on Android and 84.9–85.3% on the JVM. JVM median time fell
by 0.6–5.3% in the first run. Douyin JVM P95 rose in all three
[runs](benchmarks/market/README.md#platform-measurements).
The LZ4 inputs were made by compressing the original DEX
bytes with liblz4. The APK entries themselves use DEFLATE.

We also tried the JVM two-buffer DEX reader on Android. Across all
154 root DEX files, each APK took longer at the median. We kept the
serial Android implementation.

| Pixel 9a · DEX table query | Serial P50 / P95 (s) | Trial P50 / P95 (s) |
| --- | ---: | ---: |
| WeChat | 0.69 / 0.73 | 0.70 / 0.90 |
| QQ | 1.43 / 1.85 | 1.60 / 2.03 |
| Douyin | 1.60 / 3.12 | 1.97 / 2.19 |
| Bilibili | 1.03 / 2.17 | 1.33 / 1.60 |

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

| APK | Runtime | Identity | Basic | Full | Indexed | Overview |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| WeChat 8.0.81 | Pixel 9a | 9.63 / 13.19 | 10.12 / 13.37 | 15.67 / 30.88 | 29.15 / 42.28 | 20.38 / 28.66 |
| QQ 9.5.0 | Pixel 9a | 9.10 / 13.41 | 9.22 / 16.09 | 10.76 / 15.90 | 33.61 / 51.98 | 20.73 / 28.76 |
| Douyin 41.7.0 | Pixel 9a | 13.98 / 21.02 | 14.45 / 22.82 | 19.81 / 33.28 | 47.16 / 120.31 | 29.62 / 36.92 |
| Bilibili 9.24.0 | Pixel 9a | 6.74 / 9.88 | 7.91 / 12.51 | 9.77 / 11.82 | 26.29 / 45.15 | 18.31 / 29.43 |
| WeChat 8.0.81 | Mac JVM | 1.78 / 1.86 | 1.79 / 1.87 | 2.73 / 5.09 | 5.18 / 5.88 | 3.37 / 5.75 |
| QQ 9.5.0 | Mac JVM | 1.88 / 2.11 | 1.91 / 2.19 | 2.64 / 3.06 | 9.30 / 11.19 | 5.39 / 5.91 |
| Douyin 41.7.0 | Mac JVM | 2.80 / 3.03 | 2.77 / 3.47 | 3.90 / 4.47 | 10.35 / 13.02 | 5.94 / 7.67 |
| Bilibili 9.24.0 | Mac JVM | 1.39 / 1.68 | 1.39 / 1.60 | 1.97 / 3.05 | 6.78 / 8.79 | 3.94 / 4.51 |

Compared with the indexed query in the same build, `Apk.overview` used
30.1% to 38.3% less time on the Pixel and 34.8% to 42.6% less time
on the desktop JVM. The ranges cover the four median timings.

### Overview on Native and web targets

We also measured Kotlin/Native on macOS and JS and Wasm in headless
Chrome 159. Each cell shows **P50 / P95 in ms**
after 4 warmups and 21 samples. The browser opened a local Blob.
Loading the Blob was outside the timing window.

| APK | macOS arm64 | Chrome JS | Chrome Wasm |
| --- | ---: | ---: | ---: |
| WeChat | 62.38 / 63.42 | 79.20 / 111.80 | 113.20 / 344.40 |
| QQ | 91.40 / 103.06 | 98.40 / 113.40 | 198.00 / 408.50 |
| Douyin | 117.75 / 126.37 | 130.60 / 152.00 | 145.20 / 161.30 |
| Bilibili | 63.49 / 66.02 | 85.40 / 123.30 | 90.10 / 98.60 |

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

| APK | DEX files | Inflated MiB | Pixel serial | Mac serial | Mac two workers |
| --- | ---: | ---: | ---: | ---: | ---: |
| WeChat | 18 | 183.43 | 0.60 / 0.61 | 0.63 / 0.64 | 0.35 / 0.36 |
| QQ | 43 | 430.72 | 1.36 / 1.38 | 1.36 / 1.40 | 0.73 / 0.74 |
| Douyin | 54 | 454.38 | 1.60 / 3.50 | 1.53 / 1.56 | 0.81 / 0.83 |
| Bilibili | 39 | 322.77 | 1.14 / 1.26 | 1.01 / 1.03 | 0.56 / 0.56 |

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

| APK | Pixel P50 / P95 | Mac JVM P50 / P95 | Pixel allocated MiB | Mac JVM allocated MiB |
| --- | ---: | ---: | ---: | ---: |
| WeChat | 0.72 / 0.74 | 0.66 / 0.66 | 83.9 | 67.4 |
| QQ | 1.95 / 1.97 | 1.49 / 1.57 | 264.1 | 188.6 |
| Douyin | 1.94 / 2.54 | 1.59 / 1.59 | 107.8 | 94.8 |
| Bilibili | 1.40 / 2.72 | 1.06 / 1.07 | 81.6 | 71.1 |

Allocation is the median cumulative amount per invocation. It can exceed
the live heap size. See the [mixed results](benchmarks/market/mixed.csv)
for byte counters and sampled heap growth.

The [reverse-order run](benchmarks/market/repeat.csv) showed variation
in both directions. Bilibili P95 fell from 2.72 s to 1.24 s, while WeChat
P95 rose from 0.74 s to 1.09 s. The table shows the first run.

### DEX header reads and class enumeration

These Pixel 9a measurements use the same four APKs. Each cell shows
**P50 / P95**. Fresh index and Selective each open a new archive.
Existing index reuses an archive after calling `entries()`. All three
measure `dexFiles()`.

| APK | Fresh index ms | Selective ms | Existing index ms | All classes s | First 64 classes ms |
| --- | ---: | ---: | ---: | ---: | ---: |
| WeChat | 16.15 / 25.31 | 10.11 / 13.31 | 2.33 / 3.78 | 0.66 / 0.68 | 32.39 / 37.96 |
| QQ | 27.34 / 38.48 | 14.03 / 22.84 | 4.71 / 6.34 | 1.50 / 1.52 | 28.34 / 37.38 |
| Douyin | 26.19 / 32.46 | 15.89 / 18.36 | 5.28 / 5.95 | 1.65 / 1.66 | 29.02 / 33.27 |
| Bilibili | 17.00 / 24.48 | 8.97 / 12.33 | 3.42 / 8.91 | 1.11 / 1.12 | 43.40 / 44.89 |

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
| WeChat | 2.35 / 5.26 | 14.24 / 68.69 | 1.03 / 1.07 | 1.75 / 3.08 |
| QQ | 1.56 / 1.95 | 8.22 / 37.68 | 0.76 / 0.83 | 4.54 / 9.50 |
| Douyin | 2.37 / 4.05 | 10.09 / 29.30 | 1.17 / 1.29 | 2.83 / 16.88 |
| Bilibili | 1.48 / 2.10 | 7.08 / 30.96 | 0.69 / 0.78 | 2.96 / 9.88 |

The [benchmark guide](benchmarks/market/README.md) covers input hashes,
reproduction, memory use and the historical baseline.
The [CSV](benchmarks/market/results.csv) includes timings, byte counts
and allocation counters. The [R8 comparison](benchmarks/README.md#r8-size-for-the-same-consumer)
measures release code size separately.

## Scope

kapk reads files. It does not install, edit, repackage, or verify the
cryptographic signatures of APKs. The instruction reader extracts static references.
The library does not execute code from the archive.
