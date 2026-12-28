# kapk

kapk is a read-only APK parser in development for Kotlin Multiplatform.
The prototype scans ZIP32 and ZIP64 directories in files and browser blobs.
It can retain a reusable index, read stored and deflated entries, and
verify their size and CRC. Nested ranges share input and output limits.
The binary XML reader emits namespace, element, and text events.
Manifest queries and resource resolution are still in development.
No artifact has been published.

The first planned consumer is [LibChecker](https://github.com/LibChecker/LibChecker).
The library will also let desktop and web applications inspect APKs without
an Android runtime.

## Build and test

The full test suite needs an Apple silicon Mac, a JDK compatible with the
Gradle wrapper, Android SDK Platform 36, Chrome, and an Android device or
emulator running API 26 or later. Set `ANDROID_HOME` to the SDK directory
and select a device from `adb devices`.

```sh
./gradlew assemble
./gradlew jvmTest macosArm64Test jsBrowserTest wasmJsBrowserTest testAndroidHostTest
ANDROID_SERIAL="<serial>" ./gradlew connectedAndroidDeviceTest
```

Replace `<serial>` with the device serial. The two browser tasks run the
same fixtures in headless Chrome. See [AGENTS.md](AGENTS.md) for the
source set layout and verification requirements.

## Read compiled XML

Pass the bytes of a compiled XML entry to `BinaryXml.visit` from a coroutine.
Attributes keep their original namespace, resource ID, raw text, and typed
value. Supply an `include` predicate to skip values you do not need.

```kotlin
BinaryXml.visit(xmlBytes) { event ->
    if (event is XmlEvent.Start) println(event.name.local)
}
```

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

The next milestone covers component and permission declarations, explicit
base and split APK sets, native library offsets, and signing block inspection.
Finding a signing block alone cannot establish that a signature is valid.

APKS and XAPK member selection, DEX analysis, and ELF segment inspection
are separate follow-up projects. APK installation, editing, and repackaging
are outside the scope of kapk.
