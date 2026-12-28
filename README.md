# kapk

kapk is a read-only APK parser in development for Kotlin Multiplatform.
The prototype scans ZIP32 and ZIP64 directories in files and browser blobs.
It can retain a reusable index, read stored and deflated entries, and
verify their size and CRC. Nested ranges share input and output limits.
The binary XML reader emits namespace, element, and text events.
Manifest queries cover identity, SDK levels, application attributes,
permissions, features, components, intent filters, and metadata.
No artifact has been published.

The first planned consumer is [LibChecker](https://github.com/LibChecker/LibChecker).
The library will also let desktop and web applications inspect APKs without
an Android runtime.

## Build and test

The full test suite needs an Apple silicon Mac, a JDK 17 toolchain,
Android SDK Platform 36, Chrome, and an Android device or
emulator running API 26 or later. Set `ANDROID_HOME` to the SDK directory
and select a device from `adb devices`.

```sh
./gradlew assemble
./gradlew jvmTest macosArm64Test jsBrowserTest wasmJsBrowserTest testAndroidHostTest
ANDROID_SERIAL="<serial>" ./gradlew connectedAndroidDeviceTest
```

Replace `<serial>` with the device serial. The two browser tasks run the
same fixtures in headless Chrome. See [AGENTS.md](AGENTS.md) for the
source set layout and verification requirements. The optional
[Android benchmarks](benchmarks/README.md) compare LibChecker and kapk
on the same files and measure the R8 code size of a sample consumer.

## Read a manifest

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

Check `ParseResult.Partial` before relying on a negative result. It contains
the available data and a list of issues. `getOrThrow()` accepts only complete
results. Opening an invalid archive throws `ApkException`. Cancellation
propagates to the caller.

`Apk.borrow(source)` leaves a custom `RandomAccessSource` open. Keep its
contents stable. Custom sources buffer compressed ranges up to
`ApkOptions.maxBufferBytes`. File and Blob adapters stream those ranges.

## Resolve resources

Read an application label directly when it is literal text. If the label
is a reference, ask for a locale explicitly.

```kotlin
suspend fun label(apk: ApkArchive, locale: String): String? {
    val label = apk.readManifest().getOrThrow().application?.label ?: return null
    return label.text ?: label.reference?.let {
        apk.resources.resolveString(it, locale).getOrThrow()
    }
}
```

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
and native library records carry their source split.

`apk.nativeLibraries()` lists direct children of `lib/<abi>/` and reports
the offset of the first data byte. `zipAligned16KiB` is null for compressed
entries. ELF load segment alignment needs a separate check.

`apk.signingInfo()` reports JAR signature file indicators and APK Signing
Block IDs. The result is always `NOT_VERIFIED`. Checking package metadata
does not establish signer identity or whether the APK can be installed.

## First release

The first release targets Android, desktop JVM, macOS on Apple silicon
(`macosArm64`), and browsers running either Kotlin/JS (`js`) or Kotlin/Wasm
(`wasmJs`). iOS is planned for a later release.

| Question | Planned capability |
| --- | --- |
| What's in the APK? | List ZIP and ZIP64 entries, read stored and deflated data, and list native libraries by ABI. |
| Which app is it? | Read the package name, split name, version, SDK declarations, and application attributes from the manifest. |
| What does the app call itself? | Follow a label reference into `resources.arsc`, list packaged locales, and look up strings for a specific configuration. |

## How a query works

To read a package name in a browser, kapk will read the end of the selected
file, locate the ZIP central directory, and find `AndroidManifest.xml`.
It can then decode the manifest without loading the whole APK or reading
the DEX files. Further queries can reuse the same archive index.

```mermaid
flowchart TD
    Source["File, byte array, browser Blob, or custom source"] --> IO["Bounded random access"]
    IO --> ZIP["ZIP / ZIP64 directory and entry readers"]
    ZIP --> XML["Android binary XML (AXML)"]
    XML --> Manifest["Manifest declarations"]
    ZIP --> Table["Resource table (ARSC)"]
    Manifest --> Label["Application label lookup"]
    Table --> Label
    ZIP --> Libraries["Native libraries by ABI"]
```

For example, if the manifest declares `android:label="@string/app_name"`,
the manifest reader will preserve the resource ID. Callers can request
the text separately. A damaged resource table should still leave the
package name and original label reference available.

## Later work

APKS and XAPK member selection, DEX analysis, and ELF segment inspection
are separate follow-up projects. APK installation, editing, and repackaging
are outside the scope of kapk.
