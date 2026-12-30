# kapk

[![GitHub Packages 0.2.7](https://img.shields.io/badge/GitHub_Packages-0.2.7-0969da?logo=github)](https://github.com/LibChecker/kapk/packages/3501384)
[![Maven publication](https://github.com/LibChecker/kapk/actions/workflows/publish.yml/badge.svg)](https://github.com/LibChecker/kapk/actions/workflows/publish.yml)

[English](README.md)｜**简体中文**

kapk 是一个基于 Kotlin Multiplatform 的只读 APK 解析库。无需安装 APK，就能读取清单、解析资源、检查原生库或列出 DEX 中的声明。打开一次 APK 后，多次查询可以复用同一份 ZIP32 或 ZIP64 索引。

解析过程不依赖 Android 框架服务。

[可选的 libdeflate 加速](#可选的-libdeflate-加速)｜[架构](#架构)｜[性能基准](#性能基准)｜[Kotlin 示例](samples/consumer/src/commonMain/kotlin/Example.kt)

## 从 GitHub Packages 安装

在 `settings.gradle.kts` 中添加 Maven 仓库。只需声明根模块的依赖坐标，Gradle 就会根据目标平台选择对应的 Android、JVM、Apple、Linux、Windows、JS 或 Wasm 模块。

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

即使是公开的 Maven 包，[GitHub 也要求身份验证](https://docs.github.com/en/packages/working-with-a-github-packages-registry/working-with-the-gradle-registry#authenticating-to-github-packages)。在 `~/.gradle/gradle.properties` 中，将 `githubPackagesUsername` 设为 GitHub 用户名，将 `githubPackagesPassword` 设为具有 `read:packages` 权限的个人访问令牌（经典）。请勿将令牌提交到 Git。

如果使用 GitHub Actions，给作业授予 `packages: read` 权限，并允许工作流所在的仓库读取该包。在执行 Gradle 的步骤中传入以下环境变量。

```yaml
env:
  ORG_GRADLE_PROJECT_githubPackagesUsername: ${{ github.actor }}
  ORG_GRADLE_PROJECT_githubPackagesPassword: ${{ github.token }}
```

Kotlin Multiplatform 模块在 `commonMain` 中添加 kapk。

```kotlin
kotlin {
    sourceSets {
        commonMain.dependencies {
            implementation("io.github.libchecker:kapk:0.2.7")
        }
    }
}
```

Android 或 JVM 模块在 `build.gradle.kts` 中使用相同的依赖坐标。

```kotlin
dependencies {
    implementation("io.github.libchecker:kapk:0.2.7")
}
```

### 可选的 libdeflate 加速

如果需要完整读取压缩的 DEX 文件，在同一个依赖块中加入下面这一行，并保持两个模块的版本一致。`apk.scanDex(query)` 和 `apk.readEntry(name)` 等现有调用在满足条件时会自动使用 libdeflate。仅依赖核心库时，应用不会引入 libdeflate 的二进制文件。

```kotlin
implementation("io.github.libchecker:kapk-libdeflate:0.2.7")
```

| 目标平台 | 扩展的工作方式 |
| --- | --- |
| Android API 24+ | AAR 包含 arm64-v8a、armeabi-v7a、x86 和 x86_64 的原生库及 R8 消费者规则，应用无需额外配置。 |
| 桌面 JVM | JAR 将当前平台的动态库释放到私有临时目录后加载。支持 macOS 和基于 glibc 的 Linux（x64、arm64），以及 Windows x64。 |
| Kotlin/Native | KLIB 在下文列出的 Apple、Linux 和 Windows 目标上静态链接解压器。 |
| 浏览器 JS 和 Wasm | 可在 `commonMain` 中正常声明依赖。两个目标都继续使用浏览器的 `DecompressionStream("deflate-raw")`。 |

Android 和 JVM 会在首次符合条件的读取中查找扩展。原生库缺失或加载失败时，仍使用平台解压器。Kotlin/Native 会在启动时自动注册已链接的扩展。如果自定义链接器移除了未引用的模块，可在 `nativeMain` 中调用一次 `io.github.libchecker.kapk.libdeflate.installLibdeflate()`。

要在独立测试中确认是否使用了扩展，可比较读取前后的 `io.github.libchecker.kapk.libdeflate.Libdeflate.decodedEntries`。这个进程级计数器统计原始解压成功的次数，计数发生在 ZIP 校验之前。

扩展支持从顶层文件或字节数组完整读取 DEFLATED 条目。压缩输入最多为 8 MiB，声明的解压后大小须在 1–32 MiB 之间。输入和输出数组、JNI 可能产生的副本及为解压器预留的 64 KiB 空间，合计不得超过 `ApkOptions.maxBufferBytes`。共享同一读取预算的操作同时最多使用一个加速工作区。

仅读取前缀、流式读取、读取嵌套 APK、使用自定义数据源、启用 JVM 并行预读或预算不足时，均沿用平台解压器。

解压和计算 CRC 时都会检查协程是否已取消。即使读取失败或取消，已计入的压缩输入和已产生的输出仍会占用预算。遇到损坏的条目时，不会换用另一个解压器重试。速度、内存和包体积见 [libdeflate 配对测试](#使用-libdeflate-完整扫描-dex)。

### 使用本地源码

开发时，在 `settings.gradle.kts` 中添加 `includeBuild("../kapk")`，并在模块中声明 `implementation("io.github.libchecker:kapk")`。这种方式无需 GitHub 凭据。

[接入示例](samples/consumer/src/commonMain/kotlin/Example.kt)支持本地源码和已发布的依赖。在 kapk 仓库根目录执行 `./gradlew -p samples/consumer jvmTest` 即可测试本地源码。添加 `-PkapkVersion=0.2.7` 可改用已发布的模块，再添加 `-PkapkAccelerated` 可启用扩展。

## 选择 API

[APK 概览](#读取-apk-概览)｜[清单](#读取清单)｜[ZIP 条目](#检查-zip-条目)｜[资源](#解析资源)｜[编译后的 XML](#读取已编译的-xml)｜[APK 集合](#检查-apk-集合)｜[DEX 与 ELF](#检查-dex-和-elf)

| 需求 | Kotlin 入口 |
| --- | --- |
| 读取包标识 | `Apk.identity(input)` |
| 扫描一次 ZIP 目录获取 APK 概览 | `Apk.overview(input, locale = "fr")` |
| 复用一份索引执行多次查询 | `Apk.open(input).use { apk -> ... }` |
| 在同一作用域读取选定的拆分包 | `Apk.withSet(input, device) { set -> ... }` |
| 解析其他读取器提供的二进制清单 | `ApkManifest.read(xml)` |
| 遍历任意根元素的已编译 XML 资源 | `BinaryXml.visit(xml) { event -> ... }` |
| 格式化已编译的 XML，可选语法标记 | `BinaryXml.format(xml)` 或 `BinaryXml.formatWithTokens(xml)` |
| 读取 ELF 依赖或遍历符号 | `apk.elfNeeded(entry)` 或 `apk.visitElfSymbols(entry, visitor)` |
| 读取根目录中的 DEX 文件头且不保留目录索引 | `Apk.open(input, ApkOptions(selective = true)).use { it.dexFiles() }` |
| 遍历类定义，无需缓冲整个 DEX | `apk.visitDexClasses { file, ordinal, descriptor -> ... }` |
| 检查 DEX 指令和引用 ID | `apk.openDex()` 或 `Dex.tryOpen(bytes)` |

| 平台 | 编译目标 | 输入 |
| --- | --- | --- |
| Android API 24+ 和桌面 JVM | Android、`jvm` | 文件路径、字节数组、自定义数据源 |
| Apple 芯片上的 macOS | `macosArm64` | 文件路径、字节数组、自定义数据源 |
| iOS 设备和 Apple 芯片上的模拟器 | `iosArm64`、`iosSimulatorArm64` | 文件路径、字节数组、自定义数据源 |
| Linux | `linuxArm64`、`linuxX64` | 文件路径、字节数组、自定义数据源 |
| Windows x64 | `mingwX64` | 文件路径、字节数组、自定义数据源 |
| 浏览器 | `js`、`wasmJs` | File、Blob、字节数组、自定义数据源 |

使用 JavaScript 或 TypeScript 时，确保 PATH 中有 Node.js 和 npm，然后执行 `./gradlew packJsSdk`。生成的[浏览器 SDK](sdk/README.md) 位于 `build/sdk/kapk.mjs`，也可使用 `build/` 目录下的本地 npm 压缩包。

使用 Swift 时，在装有 Xcode 的 macOS 上执行 `./gradlew :assembleKapkReleaseXCFramework`。生成的静态框架 `build/XCFrameworks/release/Kapk.xcframework` 包含 ARM64 真机和模拟器两个切片。[Swift 示例](sdk/apple/Smoke.swift)演示了如何打开文件、读取清单并解析资源别名。

如需加速，构建 `:kapk-libdeflate:assembleKapkReleaseXCFramework`，使用 `kapk-libdeflate/build/XCFrameworks/release` 下的 `Kapk.xcframework`。它已导出核心 API，只需链接这一个框架。

## 构建与测试

**构建与测试环境**

- JDK 25 用于构建并提供 JNI 头文件。Android 与桌面 JVM 产物仍兼容 Java 17 字节码。
- Android SDK Platform 36。将 `ANDROID_HOME` 指向 SDK 目录。
- Chrome 用于浏览器测试。
- Android 设备或模拟器需运行 API 24 或更高版本。运行 `adb devices` 查看可选设备。

**Apple 平台额外要求**

- 搭载 Apple 芯片的 Mac
- Xcode
- iOS 模拟器运行时（仅 iOS 测试需要）

**从源码构建 kapk-libdeflate 所需的额外工具**

- Python 3.12+
- Git
- curl
- Android NDK 27.0.12077973（构建 Android 版本时需要）
- Zig 0.17.1（交叉编译 Linux 和 Windows 版本时需要，构建桌面 JAR 也包含这一步）

将 `KAPK_ZIG` 指向 Zig 可执行文件，或在 Python 环境中运行以下命令安装指定版本的 Zig。

```sh
python3 -m pip install --require-hashes --only-binary=:all: -r kapk-libdeflate/native/requirements.txt
```

构建过程会下载并校验 [libdeflate 1.27](kapk-libdeflate/native/README.md)。使用 Maven 依赖的项目无需安装这些额外工具。只构建核心模块时，在任务名称前加上 `:`，例如 `./gradlew :jvmTest`。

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

在 Apple 芯片上，最后一条命令会交叉编译 Windows x64 测试程序。要实际运行测试，请在 Windows 上执行 `gradlew.bat mingwX64Test`。[Windows 工作流](.github/workflows/windows.yml)会检查实际执行的用例数。

将 `<serial>` 替换为设备序列号。浏览器测试使用无头 Chrome。Linux 脚本在隔离的 Debian 容器中运行交叉编译的测试，需要 Docker 支持 ARM64 和 x86-64。测试样本说明见 [AGENTS.md](AGENTS.md)，读取器和 R8 的对比见 [Android 基准测试](benchmarks/README.md)。

## 读取 APK 概览

```kotlin
val info = Apk.overview(bytes, locale = "fr").getOrThrow()
println(info.identity.packageName to info.applicationLabel)
println(info.dexFiles.sumOf { it.header.classes })
```

概览包含 Basic 级别的清单、ZIP 条目总数、根目录 DEX 文件头、原生库及其偏移量、签名相关标记、资源语言区域和应用名称。清单缺失或存在歧义时，查询会失败。可选部分损坏时，仍可能得到部分概览。根据空列表判断某项内容不存在之前，请先检查 `issues`。

对已打开的归档调用 `apk.overview()` 时，如果已有完整索引，就会直接复用。否则会检查整个目录，只保留本次查询所需的候选条目。如果后续查询也需要完整索引，可先调用 `apk.entries()`。仅读取文件头无法校验整个 DEX 文件或任何签名。

## 读取清单

只查询一次时，可调用 `Apk.identity(input)`、`Apk.manifest(input, query)` 或 `Apk.inspect(input)`。这些快捷方法会关闭自己打开的归档，借用的自定义数据源则由调用方管理。输入可以是字节数组、本地路径、Android 和 JVM 上的 Java 文件对象，或浏览器中的 Blob。需要以结果对象接收打开失败的信息时，使用 `Apk.tryOpen`，自定义数据源使用 `Apk.tryBorrow`。

请在协程中调用挂起函数。所有平台都支持 `Apk.open(bytes)`，支持本地文件的平台可用 `Apk.open(path)`，浏览器中的 File 或 Blob 可传给 `Apk.open(file)`。阻塞式文件访问应放在工作线程上。

```kotlin
import io.github.libchecker.kapk.*

suspend fun componentNames(bytes: ByteArray): List<String> =
    Apk.open(bytes).use { apk ->
        val manifest = apk.readManifest(ManifestQuery.Full).getOrThrow()
        manifest.components.orEmpty().map { it.qualifiedName }
    }
```

`Apk.inspect(bytes)` 扫描清单但不保留索引。如果要多次查询，请保持归档打开。`ManifestQuery.Identity` 会跳过组件和权限的值。列表为 null 表示未请求该部分，完整结果中的空列表则表示没有相关声明。

只接受完整结果时，使用 `getOrNull()` 或 `getOrElse { issues -> ... }`。可以接受部分结果时，显式调用 `valueOrNull()`。`map` 和 `flatMap` 会保留之前的问题记录。`onComplete`、`onPartial` 和 `onFailure` 在执行回调后返回原始结果。

在断定某项内容不存在前，检查结果是否为 `ParseResult.Partial`。它包含已获取的数据及问题列表。`getOrThrow()` 只接受完整结果。打开无效归档会抛出 `ApkException`，协程取消会传播到调用方。

`Apk.borrow(source)` 不会关闭自定义 `RandomAccessSource`。使用期间请保持内容不变。自定义数据源会缓冲压缩数据，大小受 `ApkOptions.maxBufferBytes` 限制。文件和 Blob 适配器支持流式读取这些数据。

### 清单声明与按需读取

`ManifestQuery()` 和 `readManifest()` 默认选择 `Basic`，包含包标识、SDK、应用信息、根元素属性和 overlay 声明。只需包名和拆分包信息时可选择 `Identity`，`Full` 则请求所有受支持的声明。

```kotlin
val query = ManifestQuery.Basic + ManifestField.PERMISSIONS + ManifestField.INTENT_FILTERS
val manifest = apk.readManifest(query).getOrThrow()
val sdkOnly = ManifestQuery.of(ManifestField.SDK)
```

请求 Intent 过滤器时，结果也会包含所属组件。若要同时读取应用和组件上的元数据或属性，请将 `COMPONENTS` 与 `METADATA` 或 `PROPERTIES` 一起请求。

每个打开的归档默认最多缓存两份完整结果。相同的并发请求共享一次解码。如果缓存结果已涵盖本次所需字段，就会复用该结果并省略未请求的字段。关闭归档会释放缓存。可设置 `ApkOptions(maxManifestCacheEntries = 0)` 禁用缓存。失败和部分结果不会进入缓存。

如果其他读取器已经打开归档，可调用 `ApkManifest.read(xmlBytes, ManifestQuery.Full)`。完整结果分别保留应用属性和组件属性，也会保留空的 Intent 过滤器，列出静态库版本和证书摘要。可直接从清单读取 `overlay`、`sharedUserId` 和 `compileSdkVersion`。

只查询某个标志时，指定对应的元素和属性名即可。资源引用在调用方解析前会保留其类型。例如，尚未解析的布尔引用与显式声明的 false 含义不同。

```kotlin
val nodes = apk.readManifestAttributes(setOf("allowBackup"), setOf("application")).getOrThrow()
val flag = nodes.singleOrNull()?.attributes?.android("allowBackup")?.value
val literal = flag?.asBoolean()
val reference = flag?.reference
```

`BinaryXml.manifestAttributes` 支持从已编译的字节中按同样的方式提取属性。即使 AAPT2 移除了命名空间，只要仍保留框架属性 ID，`BinaryXml.localeConfig` 就能保留语言区域引用。元数据会区分显式指定的 `android:resource` ID 和 `android:value` 中的引用。可选字符串损坏时，部分结果里仍可能保留其键。

对其他已编译的 XML，`BinaryXml.visit(bytes)` 会依次发出命名空间、元素开始、文本和元素结束事件。根元素深度为零。每个属性都保留命名空间、局部名称、资源 ID、原始文本和带类型的 `AndroidValue`。使用 `include` 筛选属性。

输入无效时，访问器会抛出异常，此前的回调可能已经执行。如果需要完整的树，请在遍历成功后再对外提供结果。`BinaryXml.visitChecked(xml, XmlName(null, "manifest")) { ... }` 可指定根元素并返回 `ParseResult`。非根元素中的字符串无效时，部分结果中仍可能保留对应的键。

已持有字节数据且需要同步读取时，可使用 `BinaryXml.visitElements`。只为需要读取属性的子树返回访问器。这种方式会跳过文本事件。设置 `validateStringPool = true` 后，即使是跳过的字符串，也会检查长度、终止符和样式范围。可通过 `checkCancelled` 回调中断耗时较长的遍历。回调抛出的异常会传播到调用方。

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

## 检查 ZIP 条目

`apk.entries()` 按中央目录顺序构建共享索引。可通过 `apk.findEntries { it.name?.endsWith(".so") == true }` 自定义筛选条件。设置 `ApkOptions(selective = true)` 后，可以直接扫描目录进行筛选，无需构建索引。名称为 null 表示解码失败，`rawName()` 返回原始名称字节的副本。

条目快捷查询、批量偏移查询和 ELF 布局查询需要 kapk 0.2.4 或更高版本。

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

前后缀筛选以解码后的完整路径为准，按字面值匹配并区分大小写。查询跳过无法解码的名称，保留重名记录和匹配的目录条目。要限定目录边界，请在前缀末尾加上斜杠。空字符串可匹配所有能解码的名称。

`readEntryPrefix` 可接收名称或条目对象，成功时返回指定长度的字节。长度为负或超出条目大小时返回 `MALFORMED`。缓冲区和读写预算仍然有效。仅读取前缀无法校验整个条目的 CRC。`dataOffsets` 返回以传入的条目对象为键、按请求顺序排列的映射。条目来自其他归档或本地文件头损坏时，整批查询会失败，不返回不完整的映射。

只调用一次 `dexFiles()`、`nativeLibraries()` 或 `signingInfo()` 时，可设置 `ApkOptions(selective = true)`。要在一次扫描中获取三类信息，可调用 `overview()`。需要多次查询时，先调用一次 `entries()` 构建共享索引。

未找到条目时，`entry(name)` 返回值为 null 的完整结果。遇到重名条目时，`entry` 和 `containsEntry` 都会报告歧义。此时可按顺序选取同一归档中的 `ApkEntry` 对象，分别读取。

```kotlin
val dex = apk.entry("classes.dex").getOrThrow()
if (dex != null) {
    val offset = apk.dataOffset(dex).getOrThrow()
    var bytes = 0L
    apk.readEntryTo(dex) { bytes += it.size }.getOrThrow()
    println("DEX at $offset, $bytes bytes")
}
```

`readEntry` 会缓冲整个条目，大小上限为 `maxBufferBytes`。`readEntry` 和 `readEntryTo` 都可以接收名称或条目对象。流式读取失败前可能已经交付了部分字节，只有完整读取才能确认大小和 CRC。筛选条件或输出端抛出的异常会传播到调用方。

### 按需拉取 ZIP 条目数据

ZIP 流式读取和原始 LZ4 块解码 API 需要 kapk 0.2.0 或更高版本。

使用 `withEntryReader` 顺序读取未压缩或采用 DEFLATE 压缩的条目。读取器的生命周期限于代码块内，单次读取返回的字节数可能少于请求值。提前返回会直接释放读取器，无需读完剩余数据。挂起的读取被取消后，应丢弃当前读取器并重新创建。

```kotlin
val first = apk.withEntryReader(entry) { reader ->
    val byte = ByteArray(1)
    if (reader.read(byte) == -1) null else byte[0].toInt() and 255
}
```

只有读到 `-1` 才能确认大小和 CRC。读取器可能在返回部分字节后抛出 `ApkException`。每个读取器都有独立的游标，并共享归档的读取预算。解压前会预先扣除整个压缩范围的输入预算，再按解压出的数据块扣除输出预算，即使调用方只读取一小部分也是如此。自定义 `RandomAccessSource` 仍需缓冲整个压缩范围。

在 JVM 和 Android 上，`apk.openInputStream(entry)` 会返回阻塞式 `java.io.InputStream`。请在工作线程使用，并在关闭归档前关闭所有流。读取失败时会抛出 `IOException`。

```kotlin
val magic = apk.openInputStream(entry).use { input ->
    java.io.DataInputStream(input).readInt()
}
```

对于使用旧编码的 ZIP 条目名，只有 Unicode 路径和 UTF-8 解码都无法得到名称时，`entry.nameOrElse { raw -> ... }` 才会调用自定义解码器。在 JVM 和 Android 上，如果已知编码为 ISO-8859-1，可以使用 `entry.nameOrDecode(Charsets.ISO_8859_1)`。这不会改变严格名称查询的行为。要匹配旧编码名称，请用 `findEntries` 筛选后按条目对象读取。不同条目可能解码成同一个字符串。

对于 JVM 和 Android 上的阻塞式代码，`KapkZipFile` 会打开文件、构建索引，并按目录顺序列出 `java.util.zip.ZipEntry` 对象。按名称查询时返回第一个匹配项，使用备用编码解码后也是如此。默认的备用策略会替换无效的 UTF-8 序列。对于名称必须唯一的关键条目，请继续使用 `ApkArchive` 的严格查询。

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

先关闭流，再关闭文件。跳过字节时仍需顺序读取。读取 DEFLATE 压缩的文件条目时，读取器会复用私有的 8 KiB 输出缓冲区。只有读到文件末尾才会校验大小和 CRC。

导入大型文件时，可通过 `options = ApkOptions(inputBytes = ..., outputBytes = ...)` 设置整个会话的预算，目录读取和重复读取也计入其中。默认输入预算为 512 MiB，解压输出预算为 256 MiB。适配器提供名称、大小、CRC 和存储方式（未压缩或 DEFLATE），不还原时间戳、注释或扩展字段。

### 读取原始 LZ4 块

对资源文件中的独立数据块，可使用 `Lz4Block.decodeInto(packed, target)`，输出数组大小必须恰好等于解码后的长度。解码器会用这个数组保存匹配历史。在 JVM 和 Android 上，流式接口还可以在校验整个块的同时，只复制需要的解码范围。

```kotlin
input.readLz4Block(packedSize, decodedSize, skip, target, offset, count)
```

请先根据资源大小限制校验压缩前后的长度。调用后输入流仍保持打开。成功时恰好消耗 `packedSize` 字节，最多保留 64 KiB 的历史数据和 8 KiB 的输入数据。失败时应丢弃输出。无效的块会触发 `IllegalArgumentException`。该解码器只接受没有字典、帧头或内嵌长度前缀的原始块。

## 解析资源

使用 `applicationLabel` 读取字面量或资源引用形式的应用名称。`ApkSet` 也支持相同查询。对于清单中其他带类型的值，可直接传给 `resources.resolveString`。

```kotlin
val label = apk.applicationLabel("fr").getOrThrow()
val icon = apk.applicationIconPath()
val value = apk.readManifest().getOrThrow().application?.label
val translated = apk.resources.resolveString(value, "fr-CA", fallback = false)
```

应用名称缺失或显式指定为 `@null` 时，会返回值为 null 的完整结果。引用指向不存在的资源时，可能返回部分结果。`applicationIconPath()` 会检查不带限定符的图标路径是否存在于所属 APK 中。图标渲染和设备限定符匹配由调用方负责。

`resources.locales()` 列出包中的语言区域配置。`resources.values(id)` 返回各个变体及其键、带类型的值和配置信息。`resolve(id, locale)` 会沿着简单别名查找，优先精确匹配语言区域，然后尝试不带限定符的值。可通过 `fallback = false` 禁用回退。设备限定符、主题和复杂的资源集合需要调用方进一步处理。

对未压缩的资源表，解析器在条目边界内随机读取。对压缩的资源表，每个归档在缓冲区上限内解压一次。仅读取未压缩资源表中的单个配置，无法校验整张表的 CRC。

## 读取已编译的 XML

在协程中将已编译 XML 条目的字节传给 `BinaryXml.visit`。属性会保留原始命名空间、资源 ID、原始文本和带类型的值。可通过 `include` 谓词跳过不需要的值。

```kotlin
BinaryXml.visit(xmlBytes) { event ->
    if (event is XmlEvent.Start) println(event.name.local)
}
```

### 格式化 XML

从 0.2.5 开始，`BinaryXml.format(xmlBytes)` 返回可读文本，`BinaryXml.formatWithTokens(xmlBytes)` 还会返回按位置排序的语法标记。标记使用转义后文本的 UTF-16 左闭右开区间，颜色由调用方指定。

```kotlin
val xml = BinaryXml.formatWithTokens(xmlBytes).getOrThrow()
for (token in xml.tokens) {
    println(token.kind to xml.text.substring(token.start, token.endExclusive))
}
```

每份文档创建一个 `XmlFormatter`，可传给 `visitChecked` 的 `onEvent` 参数，也可通过 `namespace`、`start`、`text`、`comment` 和 `end` 手动输入事件，再调用 `finish()`。传入的属性值无需预先转义。空标签也需要对应的结束事件。

格式化器保留属性顺序和混合内容中的空白，默认使用四个空格缩进。无法恢复编译时丢失的注释和原始拼写，未解析的资源引用保留数字 ID。`XmlFormatLimits` 默认限制输出为 8,388,608 个 UTF-16 代码单元和 262,144 个标记。属性问题可能产生 `Partial`，接受部分结果前请检查 `issues`。

## 检查 APK 集合

`ApkSet.borrow(base, splits)` 接收已打开的归档，检查包名、版本号、拆分包名称和依赖关系。使用集合期间请保持归档打开，结束后由调用方关闭。查找资源时，所有成员中精确匹配语言区域的值都优先于不带限定符的值。

解析出的值和原生库记录会标明来源拆分包。`apk.resources` 和 `set.resources` 都实现了 `ResourceResolver`。使用 `values(id)` 可查看全部配置及其来源拆分包。

`apk.nativeLibraries()` 列出 `lib/<abi>/` 下的直接子项，并报告数据首字节的偏移量。对于压缩条目，`zipAligned16KiB` 为 null。ELF 加载段的对齐情况需要单独检查。

`apk.signingInfo()` 报告 JAR 签名文件相关标记和 APK 签名块 ID，结果始终为 `NOT_VERIFIED`。检查包元数据无法确认签名者身份，也无法判断 APK 能否安装。

## 打开 APKS 或 XAPK

```kotlin
suspend fun libraries(bytes: ByteArray): ParseResult<List<NativeLibrary>> {
    val device = DeviceSpec(35, listOf("arm64-v8a"), 420, listOf("fr-CA"))
    return Apk.withSet(bytes, device) { set -> set.nativeLibraries() }
}
```

`withSet` 接受与清单快捷方法相同的输入。请在代码块中返回 `ParseResult`。无论正常返回、失败还是取消，该方法都会关闭选中的归档和外层归档。自定义数据源保持打开。需要显式选择变体和路径时，可使用 `outer.container().getOrThrow()` 和 `container.openSet`。

APKS 读取器根据 `toc.pb` 选择变体、SDK、ABI、语言和屏幕密度。对于其他筛选规则，请查看 `container.variants` 并显式传入变体编号和成员路径。扁平归档使用根目录下的 `base.apk` 和 `split_*.apk`。XAPK 使用 `manifest.json` 及其中声明的 `split_apks` 列表，不处理 OBB 文件。

嵌套集合负责管理选中的归档。未压缩的 APK 使用外层数据源的切片，DEFLATE 压缩的 APK 在集合内共享累计缓冲区上限。两种方式都无需将文件解压到磁盘。

## 检查 DEX 和 ELF

[ELF 布局](#原生库条目与-elf-布局)｜[按需读取](#按需读取-dex-数据)｜[方法体](#检查方法体)｜[批量查询](#批量查询-dex)｜[桌面 JVM 预读](#桌面-jvm-的可选预读)

- `apk.dexFiles()` 列出根目录中的各个 DEX 条目以及文件头中的计数信息，包括 DEX 041 容器里的逻辑文件。仅读取文件头无法校验整个文件。
- `apk.dexIndex("classes.dex", DexQuery(methods = true))` 读取类描述符和方法引用，也可以请求字段、字符串和类型。对于独立的 DEX 文件，使用 `Dex.read(bytes)`。
- `apk.elf(path)` 和 `Elf.read(bytes)` 返回 ELF 位数、字节序、目标架构、加载段、SONAME、依赖库和 GNU 构建 ID。`loadAligned16KiB` 描述加载段的对齐情况，请和原生库在 ZIP 中的对齐情况分别检查。

`openDex`、`visitDexClasses` 和 `elf` 会分页读取未压缩条目。查询注解时，如果数据源支持直接读取、输入预算充足，且未压缩的 DEX 能放入 `ApkOptions.maxBufferBytes` 限定的空间，`scanDex` 可以将它整体读入缓冲区。降低这个上限可让较大的未压缩条目继续按页读取。对 DEFLATE 压缩的条目进行随机访问时，该上限必须能容纳完整的解压数据。

遍历归档中的 DEX 时，每个借用的视图关闭后，遍历器会复用输出缓冲区。对于 Android、JVM 和 Native 上的文件和字节数组输入，可以直接解压到该缓冲区，并使用平台的 CRC32 实现。独立的 `openDex` 视图各自持有存储空间。每个解压出的字节仍会计入累计的 `outputBytes` 预算。

默认情况下，每个会话允许读取 512 MiB 输入和解压出 256 MiB 数据，单个条目的缓冲区上限为 64 MiB。即使每个条目都能放进内存，流式遍历仍可能耗尽累计输出预算。读取大型 APK 时，可在打开时传入 `ApkOptions` 提高累计上限。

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

对于名称不规范的条目，或按序号选出的重名条目，将当前归档中的 `ApkEntry` 传给 `dexFiles(entry)`、`visitDexFiles(entry)` 或 `visitDexClasses(entry)`。这些方法会直接读取选中的条目，跳过名称查询。一个物理条目中可以包含多个逻辑 DEX 文件。

对调用方持有的缓冲区，`Dex.visitFiles` 会依次借出每个逻辑文件的视图。复用较大的数组时，将 `byteCount` 设为有效前缀的长度。

默认情况下，旧版 DEX 的数据区末尾必须与声明的文件大小一致。仅当单文件头 DEX 的声明大小包含一段格式未知的尾部数据时，才设置 `allowTrailingData = true`。读取器会将这段尾部数据排除在所有表和操作数的读取范围之外。

```kotlin
val query = DexAnnotationQuery(types = setOf("Lkotlin/Metadata;"), elements = setOf("mv"))
Dex.visitFiles(buffer, byteCount = length) { view ->
    view.visitAnnotations(query) { annotation ->
        println(annotation.owner to annotation.elements["mv"])
    }.getOrThrow()
    DexFileVisit.CONTINUE
}.getOrThrow()
```

### 原生库条目与 ELF 布局

`nativeLibraryEntries` 可以筛选原生库条目，无需读取本地文件头或 ELF 内容。默认的 `STANDARD` 只选取 `lib/<abi>/` 下的直接子文件，要求以 `.so` 结尾，还可以指定精确的 ABI。`ASSETS` 递归查找 `assets/` 下的库。`ALL` 匹配归档内所有以 `.so` 结尾的路径，文件内容未必是 ELF。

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

默认使用解码后的名称并保留重名记录。启用 `strictNames = true` 后，如果存在无法解码的名称、Unicode 别名改动了原始或最终以 `.so` 结尾的路径，或选中的路径重名，查询就会失败。为避免漏掉被改名的库，这项检查也会覆盖筛选范围以外的名称。

`elfLayout` 接收路径或 `ApkEntry`，读取 ELF 文件头和程序头中的 `PT_LOAD` 等布局信息，跳过依赖字符串和注记。未压缩条目按页读取。对于压缩条目，解压到所需头部位置的前缀必须能放入 `maxBufferBytes` 限定的缓冲区。自定义数据源还要求整个压缩输入不超过这一上限。若程序头数量采用扩展编码，可能还需读到首个节头。

`minLoadAlignment` 表示最小的 `p_align`，`loadAligned16KiB` 还会检查文件偏移与虚拟地址是否满足对齐关系。没有加载段时，两者均为 null。对压缩条目，`storedDataOffset`、`zipAlignment` 和 `zipAligned16KiB` 均为 null。要读取选中条目的完整 ELF 信息，包括依赖和构建 ID，请使用 `apk.elf(entry)`。

### 显式读取 ELF 部分结果

从 0.2.7 开始，使用 `apk.elfLayoutEvidence(entry)` 或 `view.layoutEvidence()` 读取类型、声明的最小加载段对齐和独立的 ZIP 存储偏移。文件版本或头部大小异常时不会跟随头中的偏移。程序头残缺时只读取完整记录。无效加载段中声明的对齐值仍可能保留，不能据此断定支持 16 KiB 页面。

在 `withElfDetails` 或 `Elf.withDetails` 里，可单独选择 `view.recoverNeeded()` 和 `view.recoverSymbols(visitor = visitor)`。缺少 `DT_STRSZ` 时必须有唯一的文件映射，字符串不得越过加载段的文件范围。越界的普通符号节索引只用于判断是否非零，不会用它访问节表。其他边界、预算和取消检查仍然生效。

恢复时返回带原因的 `ParseResult.Partial`。使用 `valueOrNull()` 接受部分结果并检查 `issues`。失败时丢弃回调已收集的符号。默认严格查询保持原有行为。

### 从 JVM 或 Android 流读取 ELF（0.2.7）

如果 ZIP 实现已经选中了某个条目，可以把解压后的流直接交给 kapk，保留重复名称或改名条目的选择结果。每次查询使用一个新流，由调用方通过 `use` 关闭。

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

布局只读取头部所需的前缀。若长度为负，读取前返回 `UNSUPPORTED`。前缀受 `maxBufferBytes` 限制，无法验证尾部和 CRC，也无法推断 ZIP 数据偏移。

详情读取完整条目。长度未知时传入 `null`，已知时必须与实际长度一致。为了确认结束位置，达到上限后可能再探测一个字节。解压后的流同时受 `inputBytes` 和 `outputBytes` 限制。内存阈值取 1 MiB 与 `maxBufferBytes` 中的较小值。超过阈值时，只有提供私有目录才会临时转存，否则返回 `BUDGET`。读取器在成功、失败或取消时关闭并尝试删除临时文件。

流查询以及 `File` 和 `ByteArray` 的 `withDetails` 重载支持 `checkCancelled` 回调。遍历表项和复制数据时可抛出 `CancellationException`。每次复制最多 4 KiB，已经阻塞的读取需要先返回。失败后请用新流重试。

### 按需读取 ELF 详情

从 0.2.5 开始，可以通过 `Elf.needed(bytes)` 或 `apk.elfNeeded(entry)` 读取按原顺序排列的依赖名称字节，保留重复项并跳过 NOTE。用 `Elf.visitSymbols(bytes, visitor)` 或 `apk.visitElfSymbols(entry, visitor)` 逐条遍历静态和动态符号表。

```kotlin
val visitor = object : ElfSymbolVisitor {
    override fun namePrefixes() = listOf("example_", "plugin_")
    override fun symbol(symbol: ElfSymbol): Boolean {
        if (symbol.defined) println(symbol.name)
        return true
    }
}
val summary = apk.visitElfSymbols(entry, visitor).getOrThrow()
println(summary.hasStaticTable)
```

默认接收全部符号。多个前缀按或匹配，未命中的名称仍校验边界、编码和终止符，并计入预算。重写 `table` 可选择遍历、跳过或停止。提前停止时，尚未确认的静态表存在性为 null。查询失败时应丢弃已收集的符号。

`Elf.withDetails(bytes)` 和 `apk.withElfDetails(entry)` 允许在作用域中顺序查询布局、依赖和符号。独立文件和未压缩条目按页读取，压缩条目在 `maxBufferBytes` 范围内解压一次。对于大文件，本地调用方可用 `apk.stageElf(entry, path)` 写入私有目录中的新文件，再调用 `Elf.withDetails(path)`。成功、失败或取消后都应由调用方清理临时文件。

严格布局查询保持原有校验。显式使用 `Elf.recoverLayout(bytes)` 或 `apk.recoverElfLayout(entry)` 可以在程序头表损坏时保留已验证的加载段。部分结果的最小对齐值仅适用于已确认的段。

### 按需读取 DEX 数据

使用 `apk.hasClass("kotlin.Metadata")`、`apk.hasClassPrefix("androidx.compose.")` 和 `apk.findClasses("com.example.")` 检查类定义。每条位置信息都包含文件、类序号和描述符。`hasString` 检查字符串池，`usesString` 检查指令操作数。要根据未命中结果判断某项内容不存在，请先确认查询完整。

多次查询同一 DEX 时，可打开一个 `DexView` 复用已解码的字符串和方法原型。视图会借用 APK 或传给 `Dex.tryOpen(bytes)` 的字节数组。原有的 `Dex.open` 也返回结果对象。如需失败时抛出异常，使用 `Dex.openOrThrow`。并发读取时，每个读取器应使用独立视图。

```kotlin
apk.openDex("classes.dex").getOrThrow().use { dex ->
    println(dex.stringsWithPrefix("~~R8", maxChars = 16384).getOrThrow())
    dex.visitClassIntArrays("Lkotlin/Metadata;", "mv") { owner, version ->
        println(owner to version.toList())
    }.getOrThrow()
}
```

`visitClassIntArrays` 按顺序访问数组第一层的 `VALUE_INT` 元素。调用方可以保留返回的数组。字段缺失或值不是数组时不会触发回调。即使已经收到一些值，也应检查最终结果。

如果已有原始 DEX 文件的 `RandomAccessSource`，可使用 `Dex.openStrings` 查询字符串，无需加载整个文件。数据源归调用方所有，在视图关闭前请保持打开且内容不变。对于 DEX 041，可传入 `headerOffset` 选择逻辑文件。

```kotlin
Dex.openStrings(source, inputBytes = 64L * 1024).getOrThrow().use { strings ->
    val id = strings.findString("Lkotlin/Metadata;").getOrThrow()
    println(id)
}
```

`inputBytes` 覆盖文件头和每个请求的范围，读取失败也会计入预算。已有 `DexView` 时，可通过 `dex.strings` 共享缓存和限制。关闭任一视图都会同时关闭两者。

前缀查询利用已排序的字符串表。匹配项过长时会直接跳过，不再解码剩余内容。字符串出现在表中并不代表代码使用了它。

注解查询默认检查类上的注解。使用 `DexAnnotationQuery.sites` 可以纳入字段、方法或参数。跳过未选中的元素值时，仍遵守相同的深度和工作量限制。

### 检查方法体

`declaredMethods()` 返回方法定义、访问标志和 `code_item` 的位置。原生方法和抽象方法没有 DEX 代码。`visitInstructions` 按文件中的顺序遍历每个方法的指令，报告调用方、以代码单元为单位的偏移量、指令宽度、操作码和带类型的操作数。每个跳转表或数组数据区各占一条记录。

`findType` 和 `findMethods` 用于查询表中的 ID。`findCallers` 返回实际调用点，包括调用方 ID、目标 ID 和代码单元偏移量。自定义扫描可以使用 ID 访问器。请在关闭视图之前，在同一个逻辑 DEX 中解析这些 ID。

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

`DexVisit.STOP` 可主动结束遍历。`SKIP_METHOD` 和 `SKIP_CLASS` 可以跳过当前方法或类的剩余部分。某个操作数损坏时，仍可能从其他指令中得到部分结果。判定某个引用不存在之前，请检查查询是否完整。静态分析发现调用指令，并不能证明运行时执行过相应分支。读取器遵循 Android 的 [DEX 格式](https://source.android.com/docs/core/runtime/dex-format)和 [Dalvik 指令格式](https://source.android.com/docs/core/runtime/dalvik-bytecode)。

### 批量查询 DEX

要从同一批文件中查找类、注解值和构建标记，可在打开的 APK 或 `ApkSet` 上调用 `scanDex`。每个分组独立匹配。组内多个筛选条件满足其一即可。对于同一个筛选条件，所有非空类别都必须由同一个类满足。字符串和方法调用可以出现在这个类的不同方法中。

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

使用 `dexScanQuery { ... }` 可在多个归档之间复用查询计划。构建器接受 Java 二进制名称和 DEX 描述符。例如 `Dex.descriptor("int[]")` 返回 `[I`。重复使用组名可以追加备选条件。`calls(owner, name)` 匹配任意重载，`callsNoArgs(owner, name)` 只匹配无参方法。`poolString` 用于精确查找字符串表。空查询计划会在首次读取前被拒绝。底层的 `DexScanQuery` 接收描述符。

分组没有命中时，先检查 `evidence` 是否包含部分读取结果。每个文件的结果都包含来源拆分包、路径、逻辑文件头偏移量和匹配的类。方法 ID 和操作数 ID 仅在所属逻辑 DEX 内有效。参数列表为 null 时匹配所有重载，空列表则要求方法无参数。

只包含分组的查询可在所有分组都有匹配项后提前结束。增加注解或字符串前缀查询后，必须遍历所有 DEX。如果只需要判断是否存在，建议将可以提前结束的查询单独执行。

要获取进度，可使用 `view.scan(plan) { ordinal, total -> ... }`。访问每个类前会报告从零开始的序号。预筛选、索引或提前结束都可能使部分序号被跳过。如果损坏的 DEX 中可能有重复或未排序的 ID，可用 `view.scan(plan, resolveAtUse = true)` 在读取操作数时解析类筛选条件。独立的字符串池查询仍假定字符串已排序。

- `visitDexFiles` 每次借出一个视图，并在回调结束后将它关闭。默认范围包括根目录的 `classes.dex`，以及从 `classes2.dex` 开始、不带前导零的编号文件。`DexEntryScope.INCLUDING_NESTED` 匹配路径末段由 `classes`、零个或多个数字和 `.dex` 组成的条目，例如 `assets/classes1.dex`。它不会打开嵌套归档。
- `visitDexClasses` 无需保留整个 DEX 即可读取类描述符。对 DEFLATE 压缩的条目，它使用大小受限的偏移表，按描述符的字节顺序输出，并保留原始类序号。返回 `DexFileVisit.STOP` 可提前结束遍历，跳过剩余输出及其 CRC 校验。对于需要随机访问的布局，例如经过压缩的多文件头 DEX 041 容器，请使用 `visitDexFiles`。
- `DexView.scan` 支持复用可选的反向索引。多次查询引用前，可在视图上调用 `prepareCallerIndex(maxBytes)`。这个上限覆盖基本类型数组占用的空间。只有完整索引才会保留。调用 `dropCallerIndex()` 或关闭视图即可释放。只查询一次时，尤其是很早就能命中时，直接查找的成本可能更低。

### 桌面 JVM 的可选预读

```kotlin
val markers = apk.scanDexParallel(maxParallelBufferBytes = 64 * 1024 * 1024) {
    stringPrefix("~~R8")
    stringPrefix("~~D8")
}
```

`scanDexParallel` 和 `scanDex` 在单个归档或 APK 集合上接受相同的查询计划。对于需要读取所有 DEX 的查询，它可以同时解压两个条目，并按目录顺序处理视图、匹配项和问题记录。集合中的各成员仍按顺序处理。

预读仅适用于顶层文件或字节数组，并且至少需要两个 DEFLATED DEX 条目。`maxParallelBufferBytes` 与 `ApkOptions.maxBufferBytes` 中较小的值，必须能同时容纳两个输出缓冲区及解压器的输入块。

预算不足、数据源为借用或嵌套来源、DEX 中有未压缩的条目，或查询可以提前结束时，读取器会使用常规串行路径。将 `maxParallelBufferBytes` 设为零可禁用预读。默认的 `scanDex` 始终串行执行。

## 架构

所有平台都使用 `kapk` 的 Kotlin 解析器，Swift 框架和浏览器 SDK 也不例外。各平台的适配器负责文件访问和解压。

```mermaid
flowchart TB
    accTitle: kapk 如何读取 APK
    accDescr: 每个打开的归档对应一个读取会话。通过 ZIP 目录可访问选中的 APK、二进制 XML、资源、DEX 和 ELF。
    Local["Android、JVM 和 Native<br/>通过 Okio 读取文件"]
    Web["浏览器 JS 和 Wasm<br/>File 或 Blob 切片"]
    Memory["所有平台<br/>字节数组或自定义数据源"]
    Local --> Session["ReadSession<br/>页面缓存与字节预算"]
    Web --> Session
    Memory --> Session
    Session --> Zip["ZIP32 和 ZIP64<br/>扫描目录或复用索引"]
    Zip --> Archive["ApkArchive<br/>偏移量与签名块结构"]
    Archive --> Container["ApkContainer<br/>APKS 或 XAPK"]
    Container --> Set["ApkSet<br/>基础包与拆分包"]
    Archive --> Entries["读取 ZIP 条目<br/>可选的 libdeflate 加速"]
    Entries --> XML["二进制 XML<br/>AXML 事件"]
    Entries --> ARSC["ARSC<br/>资源配置"]
    Entries --> DEX["DexView<br/>数据表与指令"]
    Entries --> ELF["原生库<br/>ELF 加载段"]
    XML --> Manifest["清单字段<br/>有上限的缓存"]
    Manifest --> Values["ResourceResolver<br/>名称、路径与别名"]
    ARSC --> Values
    DEX --> Evidence["批量查询<br/>可选索引"]

    classDef input fill:#e6f3f0,stroke:#327568,color:#123e39
    classDef core fill:#e9efff,stroke:#5069aa,color:#152f63
    classDef reader fill:#f4f5f7,stroke:#7b8492,color:#252d3a
    class Local,Web,Memory input
    class Session,Zip,Archive,Container,Set,Entries core
    class XML,ARSC,DEX,ELF,Manifest,Values,Evidence reader
```

`Apk.identity` 定位中央目录后只读取清单。执行多次查询时，保持同一个 `ApkArchive` 打开即可复用索引。每个选中的嵌套 APK 都有自己的索引，并与外层归档共享字节预算。每次查询都会报告结果是否完整。

### ZIP 条目读取

核心库在读取压缩数据之前选择解压器。添加 [`kapk-libdeflate`](#可选的-libdeflate-加速) 后，如果需要完整读取的条目满足条件，且工作区未超出剩余预算，就会自动启用加速。

```mermaid
flowchart TB
    accTitle: kapk 如何读取 ZIP 条目
    accDescr: 未压缩条目直接读取。扩展可用且条目符合条件时使用 libdeflate，其余 DEFLATED 条目使用平台解压器。
    Entry["ZIP 条目"] -->|STORED| Stored["限定范围的切片<br/>直接读取"]
    Entry -->|DEFLATED| Choice{"读取条件满足且<br/>扩展可用？"}
    Choice -->|否| Platform["平台解压器<br/>Inflater、zlib 或浏览器 API"]
    Choice -->|是| Addon["kapk-libdeflate<br/>JNI 或 C 互操作"]
    Stored --> Data["条目数据<br/>完整读取时校验大小和 CRC"]
    Platform --> Data
    Addon --> Data

    classDef core fill:#e9efff,stroke:#5069aa,color:#152f63
    classDef builtin fill:#f4f5f7,stroke:#7b8492,color:#252d3a
    classDef optional fill:#e6f3f0,stroke:#327568,color:#123e39
    class Entry,Choice,Data core
    class Stored,Platform builtin
    class Addon optional
```

Android 和 JVM 默认使用 `Inflater`，Kotlin/Native 使用 zlib，浏览器 JS 和 Wasm 依赖 `DecompressionStream("deflate-raw")`。前缀读取、流式读取、嵌套 APK 和正在进行的 JVM 并行预读都使用平台解压器。仅读取前缀无法校验整个条目的 CRC。解压失败后不会换用其他解压器重试。

## 性能基准

测试使用同一组四个 APK，设备为运行 Android 17 的 Pixel 9a 和配备 **Apple M2 Pro** 芯片的 Mac。所有 macOS 测试都在同一台 Mac 上运行，覆盖 OpenJDK 17、Kotlin/Native 和无头 Chrome。

测试时文件缓存已预热。每次重新打开归档的测试都计入打开和关闭归档的时间。P50 表示中位数，P95 表示第 95 百分位数。每行对应一个 APK，破折号表示该项未测量。

**kapk 0.2.7**　[ELF 部分结果与压缩布局读取优化](benchmarks/market/elf/README.md#prefix-and-evidence-comparison)

**kapk 0.2.5**　[编译 XML 与 ELF 详情](benchmarks/market/elf/README.md)

**kapk 0.2.4**　[ZIP 查询与 ELF 布局](#zip-查询与-elf-布局)

**libdeflate**　[DEX 表扫描](#dex-表扫描耗时)｜[混合扫描](#混合-dex-扫描耗时)｜[CPU 与内存](#pixel-9a-的-cpu-时间与内存占用)｜[取消延迟与包体积](#取消延迟与包体积)

**其他测试**　[首次读取](#首次读取耗时)｜[跨平台概览](#native-和浏览器上的概览查询)｜[文件头与类枚举](#dex-文件头读取与类枚举)｜[缓存命中](#重复读取-basic-清单)

### ZIP 查询与 ELF 布局

本轮配对测试只使用 0.2.4 核心库，未引入 libdeflate。每次新查询都打开文件、扫描一次目录并关闭归档。名称筛选启用 `ApkOptions(selective = true)`。每对查询的结果和顺序均一致。耗时单位为毫秒。

**查找全部 `.so` 路径｜P50（毫秒）**

| APK | Pixel 9a<br/>谓词筛选 | Pixel 9a<br/>`entriesWithSuffix` | Apple M2 Pro｜JVM<br/>谓词筛选 | Apple M2 Pro｜JVM<br/>`entriesWithSuffix` |
| --- | ---: | ---: | ---: | ---: |
| 微信 | 6.81 | 4.98 | 2.57 | 1.76 |
| QQ | 12.29 | 8.17 | 6.24 | 3.53 |
| 抖音 | 14.67 | 10.28 | 3.41 | 1.93 |
| 哔哩哔哩 | 8.34 | 5.27 | 1.87 | 0.92 |

首次选择性扫描时，按 `.so` 后缀筛选的 P50 耗时在 Pixel 上下降了 26.9%–36.8%，在 Mac JVM 上下降了 31.4%–50.4%。复用完整索引时，两种查询都不再读取文件。此时 Pixel 上缩短了 5.6%–7.3%，Mac JVM 上则增加了约 0.04–0.09 毫秒。

**ELF 布局｜P50（毫秒）**

| APK | Pixel 9a<br/>完整缓冲 | Pixel 9a<br/>`elfLayout` | Apple M2 Pro｜JVM<br/>完整缓冲 | Apple M2 Pro｜JVM<br/>`elfLayout` |
| --- | ---: | ---: | ---: | ---: |
| 微信 | 1250.76 | 28.14 | 1397.27 | 23.75 |
| QQ | 932.61 | 35.88 | 743.46 | 21.69 |
| 抖音 | 944.15 | 41.97 | 1167.30 | 35.88 |
| 哔哩哔哩 | 426.66 | 24.15 | 470.92 | 13.90 |

**ELF 布局｜P95（毫秒）**

| APK | Pixel 9a<br/>完整缓冲 | Pixel 9a<br/>`elfLayout` | Apple M2 Pro｜JVM<br/>完整缓冲 | Apple M2 Pro｜JVM<br/>`elfLayout` |
| --- | ---: | ---: | ---: | ---: |
| 微信 | 1284.04 | 28.76 | 1639.42 | 99.94 |
| QQ | 961.52 | 39.02 | 940.90 | 52.96 |
| 抖音 | 1109.32 | 134.60 | 1346.71 | 63.13 |
| 哔哩哔哩 | 450.61 | 24.40 | 606.83 | 24.07 |

布局查询的耗时中位数在 Pixel 上下降了 94.3%–97.8%，在 Mac JVM 上下降了 96.9%–98.3%。这个降幅只适用于布局查询。

两种方式解析相同的 ELF 文件头、程序头和加载段。基线会完整解压压缩条目，`elfLayout` 在取得所需的头部数据后停止。两者都按页读取未压缩条目。777 个以 `.so` 结尾的条目中，759 个返回布局，18 个报告格式错误。其中 3 个文件的布局有效，但 ELF 注记段损坏，完整的 `elf` 查询仍会报告错误。

**ELF 布局｜进程 RSS 峰值（MiB）**

| APK | Pixel 9a<br/>完整缓冲 | Pixel 9a<br/>`elfLayout` |
| --- | ---: | ---: |
| 微信 | 353.9 | 177.3 |
| QQ | 324.3 | 180.5 |
| 抖音 | 354.6 | 199.3 |
| 哔哩哔哩 | 376.6 | 158.8 |

Pixel 上每种配置均在独立进程中扫描三次。RSS 包含运行时内存。即使只解压前缀，输入预算仍会预留完整的压缩范围。

<details>
<summary>其他条目查询、索引复用与内存数据</summary>

**查找 `assets/` 下的条目｜P50（毫秒）**

| APK | Pixel 9a<br/>谓词筛选 | Pixel 9a<br/>`entriesWithPrefix` | Apple M2 Pro｜JVM<br/>谓词筛选 | Apple M2 Pro｜JVM<br/>`entriesWithPrefix` |
| --- | ---: | ---: | ---: | ---: |
| 微信 | 7.11 | 4.86 | 2.62 | 2.41 |
| QQ | 12.33 | 7.49 | 6.79 | 5.90 |
| 抖音 | 14.59 | 9.97 | 3.49 | 2.02 |
| 哔哩哔哩 | 8.35 | 6.04 | 1.96 | 1.29 |

**查找 `lib/` 下的 `.so` 文件｜P50（毫秒）**

| APK | Pixel 9a<br/>谓词筛选 | Pixel 9a<br/>前后缀组合 | Apple M2 Pro｜JVM<br/>谓词筛选 | Apple M2 Pro｜JVM<br/>前后缀组合 |
| --- | ---: | ---: | ---: | ---: |
| 微信 | 7.11 | 4.52 | 2.67 | 1.54 |
| QQ | 12.30 | 6.83 | 3.62 | 1.64 |
| 抖音 | 14.89 | 8.97 | 3.38 | 1.87 |
| 哔哩哔哩 | 7.87 | 4.25 | 1.99 | 0.89 |

**读取各 SO 的前 12 字节｜P50（毫秒）**

| APK | Pixel 9a<br/>`InputStream` | Pixel 9a<br/>`readEntryPrefix` | Apple M2 Pro｜JVM<br/>`InputStream` | Apple M2 Pro｜JVM<br/>`readEntryPrefix` |
| --- | ---: | ---: | ---: | ---: |
| 微信 | 29.47 | 18.93 | 11.89 | 8.94 |
| QQ | 30.89 | 26.67 | 12.71 | 12.42 |
| 抖音 | 39.47 | 31.67 | 14.95 | 13.81 |
| 哔哩哔哩 | 20.27 | 17.67 | 9.09 | 8.82 |

**筛选标准原生库｜P50（毫秒）**

| APK | Pixel 9a<br/>谓词筛选 | Pixel 9a<br/>`nativeLibraryEntries` | Apple M2 Pro｜JVM<br/>谓词筛选 | Apple M2 Pro｜JVM<br/>`nativeLibraryEntries` |
| --- | ---: | ---: | ---: | ---: |
| 微信 | 7.32 | 4.43 | 2.79 | 2.55 |
| QQ | 12.09 | 6.98 | 6.10 | 5.20 |
| 抖音 | 15.56 | 9.61 | 3.98 | 2.29 |
| 哔哩哔哩 | 8.36 | 4.61 | 2.29 | 1.12 |

**查询标准原生库的数据偏移量｜P50（毫秒）**

| APK | Pixel 9a<br/>逐条读取 | Pixel 9a<br/>`dataOffsets` | Apple M2 Pro｜JVM<br/>逐条读取 | Apple M2 Pro｜JVM<br/>`dataOffsets` |
| --- | ---: | ---: | ---: | ---: |
| 微信 | 6.52 | 6.31 | 1.72 | 2.21 |
| QQ | 9.22 | 10.32 | 3.37 | 3.08 |
| 抖音 | 10.76 | 10.70 | 2.51 | 2.51 |
| 哔哩哔哩 | 4.90 | 4.93 | 1.43 | 1.48 |

**复用索引查找 SO｜P50（毫秒）**

| APK | Pixel 9a<br/>谓词筛选 | Pixel 9a<br/>`entriesWithSuffix` | Apple M2 Pro｜JVM<br/>谓词筛选 | Apple M2 Pro｜JVM<br/>`entriesWithSuffix` |
| --- | ---: | ---: | ---: | ---: |
| 微信 | 0.69 | 0.65 | 0.16 | 0.20 |
| QQ | 1.39 | 1.31 | 0.27 | 0.36 |
| 抖音 | 1.59 | 1.47 | 0.37 | 0.45 |
| 哔哩哔哩 | 0.85 | 0.80 | 0.21 | 0.25 |

**复用索引读取布局｜P50（毫秒）**

| APK | Pixel 9a<br/>完整缓冲 | Pixel 9a<br/>`elfLayout` | Apple M2 Pro｜JVM<br/>完整缓冲 | Apple M2 Pro｜JVM<br/>`elfLayout` |
| --- | ---: | ---: | ---: | ---: |
| 微信 | 1259.32 | 22.71 | 1018.66 | 12.27 |
| QQ | 953.37 | 21.82 | 705.55 | 15.32 |
| 抖音 | 928.30 | 26.66 | 780.78 | 15.12 |
| 哔哩哔哩 | 424.81 | 16.22 | 380.39 | 8.89 |

**ELF 布局｜每次扫描的累计分配量中位数（MiB）**

| APK | Pixel 9a<br/>完整缓冲 | Pixel 9a<br/>`elfLayout` | Apple M2 Pro｜JVM<br/>完整缓冲 | Apple M2 Pro｜JVM<br/>`elfLayout` |
| --- | ---: | ---: | ---: | ---: |
| 微信 | 355.6 | 24.3 | 354.1 | 25.1 |
| QQ | 262.3 | 26.5 | 261.7 | 27.8 |
| 抖音 | 263.8 | 33.1 | 263.0 | 34.5 |
| 哔哩哔哩 | 123.8 | 17.9 | 123.3 | 18.6 |

**ELF 布局｜文件读取量（MiB）**

| APK | Pixel 9a<br/>完整缓冲 | Pixel 9a<br/>`elfLayout` | Apple M2 Pro｜JVM<br/>完整缓冲 | Apple M2 Pro｜JVM<br/>`elfLayout` |
| --- | ---: | ---: | ---: | ---: |
| 微信 | 129.15 | 13.16 | 129.15 | 13.16 |
| QQ | 89.86 | 12.30 | 89.86 | 12.30 |
| 抖音 | 98.18 | 15.09 | 98.18 | 15.09 |
| 哔哩哔哩 | 53.38 | 8.60 | 53.38 | 8.60 |

**ELF 布局｜解压输出量（MiB）**

| APK | Pixel 9a<br/>完整缓冲 | Pixel 9a<br/>`elfLayout` | Apple M2 Pro｜JVM<br/>完整缓冲 | Apple M2 Pro｜JVM<br/>`elfLayout` |
| --- | ---: | ---: | ---: | ---: |
| 微信 | 336.32 | 1.58 | 336.32 | 1.58 |
| QQ | 241.05 | 1.48 | 241.05 | 1.48 |
| 抖音 | 238.88 | 1.85 | 238.88 | 1.85 |
| 哔哩哔哩 | 109.16 | 0.97 | 109.16 | 0.97 |

</details>

批量偏移查询简化了结果收集，实际耗时随 APK 和运行环境而变。详见[完整配对数据](benchmarks/market/entry-queries.csv)和[测量方法](benchmarks/market/README.md#entry-queries-and-elf-layout)。

### 使用 libdeflate 完整扫描 DEX

在同一个 kapk 0.2.3 构建中，使用两种解压器分别进行串行扫描。**系统** 使用平台解压器，**libdeflate** 对符合条件的条目使用[可选扩展](#可选的-libdeflate-加速)。

两种方式都计入打开归档、读取目录、解压根目录中所有 DEX、校验大小和 CRC、执行查询以及关闭归档的耗时。154 个 DEX 文件的逐字节比对结果全部一致。其中 152 个文件使用了扩展，哔哩哔哩有两个条目小于 1 MiB，未达到加速门槛。

耗时四舍五入到整数毫秒，降幅按未取整的中位数计算。对每个 APK 的每种查询，Android 进行 15 组配对测量，Mac 上的每个运行环境进行 9 组。Apple M2 Pro 的数据分为 macOS 上的桌面 JVM 和 Kotlin/Native 两组。

#### DEX 表扫描耗时

查询会检查类定义、字符串池中的目标字符串以及 D8/R8 构建标记。

![DEX 表扫描 · 系统解压器与 libdeflate 的 P50 耗时对比](benchmarks/libdeflate/charts/table.zh-CN.svg)

<details>
<summary>查看各平台的详细数据</summary>

**耗时中位数（P50，毫秒）**

| 平台 | 解压器 | 微信 | QQ | 抖音 | 哔哩哔哩 |
| --- | --- | ---: | ---: | ---: | ---: |
| Pixel 9a · Android | 系统 | 631 | 1,359 | 1,477 | 956 |
| Pixel 9a · Android | libdeflate | 381 | 774 | 892 | 577 |
| M2 Pro · macOS JVM | 系统 | 639 | 1,406 | 1,514 | 985 |
| M2 Pro · macOS JVM | libdeflate | 281 | 619 | 678 | 445 |
| M2 Pro · macOS Native | 系统 | 339 | 694 | 764 | 545 |
| M2 Pro · macOS Native | libdeflate | 269 | 535 | 610 | 430 |

**第 95 百分位耗时（P95，毫秒）**

| 平台 | 解压器 | 微信 | QQ | 抖音 | 哔哩哔哩 |
| --- | --- | ---: | ---: | ---: | ---: |
| Pixel 9a · Android | 系统 | 644 | 1,384 | 1,492 | 975 |
| Pixel 9a · Android | libdeflate | 393 | 790 | 908 | 597 |
| M2 Pro · macOS JVM | 系统 | 662 | 1,443 | 1,531 | 993 |
| M2 Pro · macOS JVM | libdeflate | 292 | 677 | 700 | 559 |
| M2 Pro · macOS Native | 系统 | 380 | 700 | 768 | 677 |
| M2 Pro · macOS Native | libdeflate | 328 | 542 | 623 | 447 |

**P50 耗时降幅**

| 平台 | 微信 | QQ | 抖音 | 哔哩哔哩 |
| --- | ---: | ---: | ---: | ---: |
| Pixel 9a · Android | 39.7% | 43.0% | 39.6% | 39.6% |
| M2 Pro · macOS JVM | 56.1% | 56.0% | 55.3% | 54.8% |
| M2 Pro · macOS Native | 20.8% | 22.8% | 20.2% | 21.0% |

</details>

#### 混合 DEX 扫描耗时

查询会读取 Kotlin 元数据，检查类名前缀、构建标记、字符串操作数和方法操作数。哔哩哔哩在 Pixel 上的 P50 耗时首次下降了 29.2%。单独复测时，调换两种解压器的起始顺序，测量 21 对，降幅为 31.8%。

![混合 DEX 扫描 · 系统解压器与 libdeflate 的 P50 耗时对比](benchmarks/libdeflate/charts/mixed.zh-CN.svg)

<details>
<summary>查看各平台的详细数据</summary>

**耗时中位数（P50，毫秒）**

| 平台 | 解压器 | 微信 | QQ | 抖音 | 哔哩哔哩 | 哔哩哔哩<br/>（复测） |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| Pixel 9a · Android | 系统 | 711 | 2,095 | 1,612 | 1,239 | 1,145 |
| Pixel 9a · Android | libdeflate | 483 | 1,398 | 1,041 | 877 | 781 |
| M2 Pro · macOS JVM | 系统 | 668 | 1,454 | 1,556 | 1,044 | — |
| M2 Pro · macOS JVM | libdeflate | 311 | 702 | 720 | 506 | — |
| M2 Pro · macOS Native | 系统 | 396 | 1,115 | 877 | 730 | — |
| M2 Pro · macOS Native | libdeflate | 330 | 911 | 741 | 627 | — |

**第 95 百分位耗时（P95，毫秒）**

| 平台 | 解压器 | 微信 | QQ | 抖音 | 哔哩哔哩 | 哔哩哔哩<br/>（复测） |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| Pixel 9a · Android | 系统 | 722 | 2,844 | 1,634 | 2,588 | 1,327 |
| Pixel 9a · Android | libdeflate | 493 | 1,790 | 1,065 | 1,579 | 795 |
| M2 Pro · macOS JVM | 系统 | 688 | 1,463 | 1,561 | 1,069 | — |
| M2 Pro · macOS JVM | libdeflate | 320 | 709 | 727 | 513 | — |
| M2 Pro · macOS Native | 系统 | 408 | 1,580 | 1,466 | 811 | — |
| M2 Pro · macOS Native | libdeflate | 346 | 1,585 | 1,001 | 762 | — |

**P50 耗时降幅**

| 平台 | 微信 | QQ | 抖音 | 哔哩哔哩 | 哔哩哔哩<br/>（复测） |
| --- | ---: | ---: | ---: | ---: | ---: |
| Pixel 9a · Android | 32.0% | 33.3% | 35.5% | 29.2% | 31.8% |
| M2 Pro · macOS JVM | 53.4% | 51.7% | 53.7% | 51.5% | — |
| M2 Pro · macOS Native | 16.6% | 18.3% | 15.5% | 14.2% | — |

</details>

#### Pixel 9a 的 CPU 时间与内存占用

以下数据来自 Pixel 9a 的首轮测量，内存单位为 MiB。同轮 Mac 测试只记录了耗时。

**每次扫描的进程 CPU 时间中位数（毫秒）**

| APK | DEX 表查询<br/>系统 | DEX 表查询<br/>libdeflate | 混合查询<br/>系统 | 混合查询<br/>libdeflate |
| --- | ---: | ---: | ---: | ---: |
| 微信 | 633 | 382 | 818 | 497 |
| QQ | 1,380 | 777 | 2,549 | 1,748 |
| 抖音 | 1,482 | 899 | 1,705 | 1,058 |
| 哔哩哔哩 | 969 | 576 | 1,331 | 1,001 |

**常驻内存峰值（RSS，MiB）**

| APK | DEX 表查询<br/>系统 | DEX 表查询<br/>libdeflate | 混合查询<br/>系统 | 混合查询<br/>libdeflate |
| --- | ---: | ---: | ---: | ---: |
| 微信 | 174.35 | 186.37 | 319.26 | 358.20 |
| QQ | 196.68 | 201.11 | 375.73 | 376.45 |
| 抖音 | 206.52 | 207.00 | 334.41 | 340.58 |
| 哔哩哔哩 | 183.19 | 191.29 | 285.81 | 300.56 |

每种配置都在新进程中扫描三次，再通过 `VmHWM` 读取整个进程的常驻内存峰值。微信混合查询的增幅最大，增加了 38.9 MiB。

**三次扫描后的进程内存占用（PSS，MiB）**

| APK | DEX 表查询<br/>系统 | DEX 表查询<br/>libdeflate | 混合查询<br/>系统 | 混合查询<br/>libdeflate |
| --- | ---: | ---: | ---: | ---: |
| 微信 | 99.44 | 111.46 | 98.92 | 283.81 |
| QQ | 121.95 | 126.30 | 147.61 | 212.11 |
| 抖音 | 131.70 | 132.34 | 137.71 | 142.14 |
| 哔哩哔哩 | 108.71 | 116.24 | 117.69 | 119.85 |

PSS 按共享进程数分摊共享内存页。这是第三次扫描结束时的单次读数，会受垃圾回收时机影响。

**每次扫描的累计分配量中位数（MiB）**

| APK | DEX 表查询<br/>系统 | DEX 表查询<br/>libdeflate | 混合查询<br/>系统 | 混合查询<br/>libdeflate |
| --- | ---: | ---: | ---: | ---: |
| 微信 | 20.82 | 24.73 | 77.75 | 81.63 |
| QQ | 28.25 | 29.65 | 246.39 | 247.80 |
| 抖音 | 30.30 | 30.52 | 97.31 | 97.50 |
| 哔哩哔哩 | 23.70 | 26.13 | 74.01 | 76.48 |

ART 会统计扫描期间分配的所有托管内存，包括之后被回收的对象。使用扩展后，累计分配量中位数增加了 0.2–3.9 MiB。

#### 取消延迟与包体积

在 JNI 解压期间发起的 100 次协程取消中，从请求取消到任务退出的耗时中位数为 0.76 毫秒，P95 为 2.07 毫秒。arm64 动态库大小为 15,448 字节。包含四种 ABI 的通用示例 APK 增加了 110,898 字节，含打包和对齐开销。

精确耗时、CPU 时间和内存数据见[配对测试 CSV](benchmarks/market/libdeflate.csv)。复现步骤见[测试方法](benchmarks/market/README.md#optional-libdeflate)，仅依赖核心库时的代码体积变化见 [R8 对比](benchmarks/README.md#r8-size-for-the-same-consumer)。下文较早的测试均使用平台解压器。

### 条目读取与 XML 解码

每张表只比较一项操作优化前后的 **P50 耗时，单位为毫秒**。浏览器读取 DEX 的测试包含解压和 CRC 校验，清单解析则从已解压的字节开始计时。各项降幅不能直接相加来推算一次 APK 扫描的总耗时。

<details>
<summary>条目读取、CRC32 与清单解析（6 张表）</summary>

**完整读取 `resources.arsc`**

| APK | Pixel 9a<br/>优化前 | Pixel 9a<br/>优化后 |
| --- | ---: | ---: |
| 微信 | 11.03 | 5.97 |
| QQ | 16.12 | 8.99 |
| 抖音 | 21.28 | 12.22 |
| 哔哩哔哩 | 47.42 | 25.70 |

**读取最大的未压缩资源文件**

| APK | Pixel 9a<br/>优化前 | Pixel 9a<br/>优化后 |
| --- | ---: | ---: |
| 微信 | 5.46 | 3.04 |
| QQ | 19.13 | 11.11 |
| 抖音 | 2.75 | 1.53 |
| 哔哩哔哩 | 1.85 | 1.15 |

**流式读取主 DEX 至文件末尾**

| APK | Pixel 9a<br/>优化前 | Pixel 9a<br/>优化后 |
| --- | ---: | ---: |
| 微信 | 31.59 | 27.41 |
| QQ | 41.23 | 33.50 |
| 抖音 | 26.22 | 22.71 |
| 哔哩哔哩 | 39.94 | 35.70 |

**直接复制解压后的 DEX 数据**

| APK | Chrome JS<br/>优化前 | Chrome JS<br/>优化后 | Chrome Wasm<br/>优化前 | Chrome Wasm<br/>优化后 |
| --- | ---: | ---: | ---: | ---: |
| 微信 | 42.90 | 32.00 | 128.10 | 102.30 |
| QQ | 49.10 | 39.10 | 152.60 | 119.50 |
| 抖音 | 34.20 | 26.70 | 112.80 | 88.20 |
| 哔哩哔哩 | 48.80 | 39.20 | 147.80 | 121.30 |

**CRC32 每次处理 8 字节**

| APK | Chrome JS<br/>优化前 | Chrome JS<br/>优化后 |
| --- | ---: | ---: |
| 微信 | 83.30 | 31.50 |
| QQ | 101.80 | 39.80 |
| 抖音 | 73.20 | 30.20 |
| 哔哩哔哩 | 97.20 | 38.50 |

**完整解析清单**

| APK | Chrome JS<br/>优化前 | Chrome JS<br/>优化后 | Apple M2 Pro｜Native Release<br/>优化前 | Apple M2 Pro｜Native Release<br/>优化后 |
| --- | ---: | ---: | ---: | ---: |
| 微信 | 6.40 | 5.40 | 4.36 | 4.07 |
| QQ | 4.40 | 3.80 | 2.64 | 2.27 |
| 抖音 | 7.10 | 6.20 | 6.97 | 6.22 |
| 哔哩哔哩 | 3.80 | 3.30 | 2.46 | 1.80 |

</details>

完整读取未压缩条目时，Android 和 JVM 的累计内存分配量中位数均下降约一半。这项改进主要影响提取整个条目的场景，按需查询少量资源时仍只读取必要的页面。在 Pixel 流式读取测试中，相比已经复用输出块的上一版读取器，分配量中位数进一步下降了 87.6%–90.6%。

完整读取 Blob 条目时，JS 和 Wasm 都直接复制浏览器的解压输出。只有 JS 使用每次处理 8 字节的 CRC32 算法。XML 字符串池在 JS 上使用平台解码器，在 Native 上使用批量复制。Android 和 JVM 试用平台 UTF-16 解码后，四个 APK 的完整清单解析耗时都增加了。

P95、分配量、复测结果和未采用的方案见[配对测试数据](benchmarks/market/entry-paths.csv)和[测试方法](benchmarks/market/README.md#entry-reads-and-xml-decoding)。

### 主 DEX 的平台优化

每张表比较在 `classes.dex` 上执行一项操作的 **P50 耗时，单位为毫秒**。计时不包含打开归档和查找条目。Native 测试使用 Apple M2 Pro 上的 macOS arm64 Release 构建，Android 测试使用 Pixel 9a。每项改动都有各自的基线。

<details>
<summary>流式读取、解压、类遍历与 LZ4（6 张表）</summary>

**流式读取并用 zlib 计算 CRC32**

| APK | Apple M2 Pro｜Native Release<br/>优化前 | Apple M2 Pro｜Native Release<br/>优化后 |
| --- | ---: | ---: |
| 微信 | 40.11 | 18.88 |
| QQ | 49.89 | 26.79 |
| 抖音 | 34.09 | 15.63 |
| 哔哩哔哩 | 47.63 | 23.09 |

**直接解压到结果缓冲区**

| APK | Apple M2 Pro｜Native Release<br/>优化前 | Apple M2 Pro｜Native Release<br/>优化后 |
| --- | ---: | ---: |
| 微信 | 19.12 | 13.92 |
| QQ | 25.74 | 18.20 |
| 抖音 | 16.83 | 11.16 |
| 哔哩哔哩 | 24.48 | 18.25 |

**遍历所有类描述符**

| APK | Apple M2 Pro｜Native Release<br/>优化前 | Apple M2 Pro｜Native Release<br/>优化后 |
| --- | ---: | ---: |
| 微信 | 23.33 | 19.45 |
| QQ | 26.57 | 19.95 |
| 抖音 | 19.48 | 14.59 |
| 哔哩哔哩 | 27.07 | 22.64 |

**读取 `InputStream` 至文件末尾**

| APK | Pixel 9a<br/>优化前 | Pixel 9a<br/>优化后 |
| --- | ---: | ---: |
| 微信 | 56.91 | 35.83 |
| QQ | 60.75 | 54.47 |
| 抖音 | 37.55 | 30.09 |
| 哔哩哔哩 | 71.67 | 49.61 |

**解码原始 LZ4 块**

| APK | Pixel 9a<br/>优化前 | Pixel 9a<br/>优化后 |
| --- | ---: | ---: |
| 微信 | 48.80 | 33.85 |
| QQ | 59.23 | 42.60 |
| 抖音 | 41.39 | 33.72 |
| 哔哩哔哩 | 58.79 | 38.30 |

**从中间截取 4 KiB 数据**

| APK | Pixel 9a<br/>优化前 | Pixel 9a<br/>优化后 |
| --- | ---: | ---: |
| 微信 | 49.00 | 36.51 |
| QQ | 58.48 | 46.31 |
| 抖音 | 43.01 | 35.12 |
| 哔哩哔哩 | 57.08 | 41.35 |

</details>

拉取式读取器复用输出缓冲区后，Android 上的累计分配量中位数下降 91.0%–91.4%，JVM 上下降 84.9%–85.3%。首轮 JVM 耗时中位数下降 0.6%–5.3%，但抖音的 JVM P95 在[三轮测试](benchmarks/market/README.md#platform-measurements)中均有所上升。LZ4 输入由 liblz4 压缩原始 DEX 字节得到，APK 内的条目使用 DEFLATE。

我们还在 Android 上试用了 JVM 的双缓冲 DEX 读取器。测试覆盖根目录中的全部 154 个 DEX 文件，四个 APK 的耗时中位数都有所上升，因此 Android 继续采用串行实现。

**Pixel 9a 的 DEX 表查询（秒）**

| APK | 串行<br/>P50 | 串行<br/>P95 | 双缓冲试验<br/>P50 | 双缓冲试验<br/>P95 |
| --- | ---: | ---: | ---: | ---: |
| 微信 | 0.69 | 0.73 | 0.70 | 0.90 |
| QQ | 1.43 | 1.85 | 1.60 | 2.03 |
| 抖音 | 1.60 | 3.12 | 1.97 | 2.19 |
| 哔哩哔哩 | 1.03 | 2.17 | 1.33 | 1.60 |

详见[测试方法](benchmarks/market/README.md#platform-measurements)、[各项操作的耗时与分配量](benchmarks/market/platform.csv)和 [Android 预读结果](benchmarks/market/android-read-ahead.csv)。下方的综合测试来自 `831bcac` 或更早的提交，均为单独测量。

### 首次读取耗时

Identity、Basic 和 Full 对应不同的清单字段范围。Indexed 和 Overview 都返回 Basic 清单、条目数量、DEX 文件头、原生库偏移量、签名相关标记、语言区域和默认应用名称。Indexed 会构建完整的 ZIP 索引，Overview 只保留当前查询需要的候选条目。每项操作预热 7 次，采样 31 次，耗时单位为毫秒。

**Identity**

| APK | Pixel 9a<br/>P50 | Pixel 9a<br/>P95 | Apple M2 Pro｜JVM<br/>P50 | Apple M2 Pro｜JVM<br/>P95 |
| --- | ---: | ---: | ---: | ---: |
| 微信 8.0.81 | 9.63 | 13.19 | 1.78 | 1.86 |
| QQ 9.5.0 | 9.10 | 13.41 | 1.88 | 2.11 |
| 抖音 41.7.0 | 13.98 | 21.02 | 2.80 | 3.03 |
| 哔哩哔哩 9.24.0 | 6.74 | 9.88 | 1.39 | 1.68 |

**Basic**

| APK | Pixel 9a<br/>P50 | Pixel 9a<br/>P95 | Apple M2 Pro｜JVM<br/>P50 | Apple M2 Pro｜JVM<br/>P95 |
| --- | ---: | ---: | ---: | ---: |
| 微信 8.0.81 | 10.12 | 13.37 | 1.79 | 1.87 |
| QQ 9.5.0 | 9.22 | 16.09 | 1.91 | 2.19 |
| 抖音 41.7.0 | 14.45 | 22.82 | 2.77 | 3.47 |
| 哔哩哔哩 9.24.0 | 7.91 | 12.51 | 1.39 | 1.60 |

**Full**

| APK | Pixel 9a<br/>P50 | Pixel 9a<br/>P95 | Apple M2 Pro｜JVM<br/>P50 | Apple M2 Pro｜JVM<br/>P95 |
| --- | ---: | ---: | ---: | ---: |
| 微信 8.0.81 | 15.67 | 30.88 | 2.73 | 5.09 |
| QQ 9.5.0 | 10.76 | 15.90 | 2.64 | 3.06 |
| 抖音 41.7.0 | 19.81 | 33.28 | 3.90 | 4.47 |
| 哔哩哔哩 9.24.0 | 9.77 | 11.82 | 1.97 | 3.05 |

**建立完整索引后读取概览**

| APK | Pixel 9a<br/>P50 | Pixel 9a<br/>P95 | Apple M2 Pro｜JVM<br/>P50 | Apple M2 Pro｜JVM<br/>P95 |
| --- | ---: | ---: | ---: | ---: |
| 微信 8.0.81 | 29.15 | 42.28 | 5.18 | 5.88 |
| QQ 9.5.0 | 33.61 | 51.98 | 9.30 | 11.19 |
| 抖音 41.7.0 | 47.16 | 120.31 | 10.35 | 13.02 |
| 哔哩哔哩 9.24.0 | 26.29 | 45.15 | 6.78 | 8.79 |

**单次扫描读取概览**

| APK | Pixel 9a<br/>P50 | Pixel 9a<br/>P95 | Apple M2 Pro｜JVM<br/>P50 | Apple M2 Pro｜JVM<br/>P95 |
| --- | ---: | ---: | ---: | ---: |
| 微信 8.0.81 | 20.38 | 28.66 | 3.37 | 5.75 |
| QQ 9.5.0 | 20.73 | 28.76 | 5.39 | 5.91 |
| 抖音 41.7.0 | 29.62 | 36.92 | 5.94 | 7.67 |
| 哔哩哔哩 9.24.0 | 18.31 | 29.43 | 3.94 | 4.51 |

在同一个构建中，与建立完整索引的查询相比，`Apk.overview` 在 Pixel 上的耗时中位数下降了 30.1%–38.3%，在桌面 JVM 上下降了 34.8%–42.6%。区间覆盖四个 APK 各自的中位数。

### Native 和浏览器上的概览查询

我们还测量了 macOS 上的 Kotlin/Native 以及无头 Chrome 159 中的 JS 和 Wasm。每组预热 4 次，采样 21 次，耗时单位为毫秒。浏览器在开始计时前打开本地 Blob。

| APK | Apple M2 Pro｜Native<br/>P50 | Apple M2 Pro｜Native<br/>P95 | Chrome JS<br/>P50 | Chrome JS<br/>P95 | Chrome Wasm<br/>P50 | Chrome Wasm<br/>P95 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| 微信 | 62.38 | 63.42 | 79.20 | 111.80 | 113.20 | 344.40 |
| QQ | 91.40 | 103.06 | 98.40 | 113.40 | 198.00 | 408.50 |
| 抖音 | 117.75 | 126.37 | 130.60 | 152.00 | 145.20 | 161.30 |
| 哔哩哔哩 | 63.49 | 66.02 | 85.40 | 123.30 | 90.10 | 98.60 |

调换 APK 测试顺序后再次运行浏览器测试，微信概览的 P95 在 JS 上降至 78.0 毫秒，在 Wasm 上降至 91.2 毫秒。QQ 的 Wasm P95 降至 108.1 毫秒。表中保留首轮结果。仅凭这两轮测试无法确定部分样本较慢的原因。

建立完整索引的耗时和构建配置见[跨平台对比](benchmarks/market/README.md#native-and-browser-overviews)。

### DEX 表查询耗时

批量查询会在根目录下的每个 DEX 中检查类定义、字符串池中的目标字符串以及 D8/R8 前缀，不遍历方法体。四个 APK 根目录下的 DEX 全部使用 DEFLATE 压缩。本次批量查询的累计输出预算为 512 MiB，前面的首次读取测试则使用默认字节预算。每种配置预热 3 次，采样 21 次。[系统解压器与 libdeflate 的对比](#dex-表扫描耗时)来自另一组配对测试。

**根目录 DEX 的数量与大小**

| APK | DEX 文件数 | 解压后大小（MiB） |
| --- | ---: | ---: |
| 微信 | 18 | 183.43 |
| QQ | 43 | 430.72 |
| 抖音 | 54 | 454.38 |
| 哔哩哔哩 | 39 | 322.77 |

**扫描耗时（秒）**

| APK | Pixel 9a<br/>串行<br/>P50 | Pixel 9a<br/>串行<br/>P95 | Apple M2 Pro<br/>JVM｜串行<br/>P50 | Apple M2 Pro<br/>JVM｜串行<br/>P95 | Apple M2 Pro<br/>JVM｜双线程<br/>P50 | Apple M2 Pro<br/>JVM｜双线程<br/>P95 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| 微信 | 0.60 | 0.61 | 0.63 | 0.64 | 0.35 | 0.36 |
| QQ | 1.36 | 1.38 | 1.36 | 1.40 | 0.73 | 0.74 |
| 抖音 | 1.60 | 3.50 | 1.53 | 1.56 | 0.81 | 0.83 |
| 哔哩哔哩 | 1.14 | 1.26 | 1.01 | 1.03 | 0.56 | 0.56 |

同一轮测试中，桌面 JVM 预读相对串行读取的耗时中位数下降了 44.7%–47.1%，代价是需要第二个输出缓冲区。Android 使用串行路径。

在 Pixel 上，抖音这轮测试的 P95 为 3.50 秒。使用相同文件和构建单独复测时，P50 为 1.45 秒，P95 为 1.47 秒。

### 混合 DEX 查询耗时

这项串行查询读取 Kotlin 元数据，检查类名前缀、构建标记、字符串操作数和方法操作数。完整扫描四个 APK 共访问 1,916,310 条指令。每个运行环境预热 3 次，采样 11 次，输出预算为 512 MiB。此时 P95 等于最慢一次采样。相同构建下系统解压器和 libdeflate 的耗时见[配对混合扫描](#混合-dex-扫描耗时)。

**扫描耗时（秒）**

| APK | Pixel 9a<br/>P50 | Pixel 9a<br/>P95 | Apple M2 Pro｜JVM<br/>P50 | Apple M2 Pro｜JVM<br/>P95 |
| --- | ---: | ---: | ---: | ---: |
| 微信 | 0.72 | 0.74 | 0.66 | 0.66 |
| QQ | 1.95 | 1.97 | 1.49 | 1.57 |
| 抖音 | 1.94 | 2.54 | 1.59 | 1.59 |
| 哔哩哔哩 | 1.40 | 2.72 | 1.06 | 1.07 |

**每次扫描的累计分配量中位数（MiB）**

| APK | Pixel 9a | Apple M2 Pro｜JVM |
| --- | ---: | ---: |
| 微信 | 83.9 | 67.4 |
| QQ | 264.1 | 188.6 |
| 抖音 | 107.8 | 94.8 |
| 哔哩哔哩 | 81.6 | 71.1 |

**采样得到的堆内存增量（MiB）**

| APK | Pixel 9a | Apple M2 Pro｜JVM |
| --- | ---: | ---: |
| 微信 | 84.6 | 61.2 |
| QQ | 174.4 | 99.5 |
| 抖音 | 66.9 | 71.6 |
| 哔哩哔哩 | 81.7 | 46.7 |

累计分配量统计扫描期间分配的总字节数，可能超过实际存活对象占用的堆空间。堆增长量由另一轮测试单独采样，每 2 毫秒检查一次托管堆，并在结束时再检查一次，可能错过短暂峰值。字节计数见[混合查询结果](benchmarks/market/mixed.csv)。这些早期测试使用平台解压器。

[逆序复测](benchmarks/market/repeat.csv)中，各项耗时有升有降。哔哩哔哩的 P95 从 2.72 秒降到 1.24 秒，微信则从 0.74 秒升到 1.09 秒。表格保留首轮结果。

### DEX 文件头读取与类枚举

以下测试在 Pixel 9a 上使用相同的四个 APK。新建索引和选择性扫描都在每次测试时重新打开归档。复用索引则先调用 `entries()`，再用同一归档查询。这三项测量的都是 `dexFiles()`。

<details>
<summary>文件头查询与类枚举（5 张表）</summary>

**新建索引（毫秒）**

| APK | Pixel 9a<br/>P50 | Pixel 9a<br/>P95 |
| --- | ---: | ---: |
| 微信 | 16.15 | 25.31 |
| QQ | 27.34 | 38.48 |
| 抖音 | 26.19 | 32.46 |
| 哔哩哔哩 | 17.00 | 24.48 |

**选择性扫描（毫秒）**

| APK | Pixel 9a<br/>P50 | Pixel 9a<br/>P95 |
| --- | ---: | ---: |
| 微信 | 10.11 | 13.31 |
| QQ | 14.03 | 22.84 |
| 抖音 | 15.89 | 18.36 |
| 哔哩哔哩 | 8.97 | 12.33 |

**复用索引（毫秒）**

| APK | Pixel 9a<br/>P50 | Pixel 9a<br/>P95 |
| --- | ---: | ---: |
| 微信 | 2.33 | 3.78 |
| QQ | 4.71 | 6.34 |
| 抖音 | 5.28 | 5.95 |
| 哔哩哔哩 | 3.42 | 8.91 |

**枚举全部类（秒）**

| APK | Pixel 9a<br/>P50 | Pixel 9a<br/>P95 |
| --- | ---: | ---: |
| 微信 | 0.66 | 0.68 |
| QQ | 1.50 | 1.52 |
| 抖音 | 1.65 | 1.66 |
| 哔哩哔哩 | 1.11 | 1.12 |

**枚举前 64 个类后停止（毫秒）**

| APK | Pixel 9a<br/>P50 | Pixel 9a<br/>P95 |
| --- | ---: | ---: |
| 微信 | 32.39 | 37.96 |
| QQ | 28.34 | 37.38 |
| 抖音 | 29.02 | 33.27 |
| 哔哩哔哩 | 43.40 | 44.89 |

</details>

`visitDexClasses` 共返回 1,702,942 个类描述符。计时前，对每个 DEX 的路径和文件头偏移量各计算一次哈希，再依次加入各个类的序号和描述符。所得 SHA-256 摘要与[早期遍历结果](benchmarks/market/comparisons.md#dex-headers-and-class-enumeration)一致。

完整遍历对每个 APK 预热 2 次，采样 9 次，P95 为最慢一次采样。文件头读取和提前结束的测试预热 5 次，采样 21 次。枚举 64 个类就停止时，当前条目的剩余部分不会被校验。分配量和堆内存数据见[遍历测试 CSV](benchmarks/market/traversal.csv)。

### 早期配对测试

这些历史测试在同一测试构建中交替运行基线和候选实现，每对实现的查询结果均一致。上文的首次读取和混合查询来自另一轮测试。

<details>
<summary>早期 DEX 与浏览器对比（3 张表）</summary>

**混合 DEX 扫描｜P50 耗时降幅**

| APK | Pixel 9a | Apple M2 Pro｜JVM |
| --- | ---: | ---: |
| 微信 | 15.0% | 2.1% |
| QQ | 26.2% | 3.4% |
| 抖音 | 12.4% | 0.4% |
| 哔哩哔哩 | 15.3% | -0.7% |

**混合 DEX 扫描｜累计分配量中位数降幅**

| APK | Pixel 9a | Apple M2 Pro｜JVM |
| --- | ---: | ---: |
| 微信 | 55.7% | 53.8% |
| QQ | 71.8% | 68.1% |
| 抖音 | 58.1% | 53.9% |
| 哔哩哔哩 | 75.4% | 71.0% |

**Blob 概览｜P50 耗时降幅**

| APK | Chrome JS | Chrome Wasm |
| --- | ---: | ---: |
| 微信 | 26.5% | 27.0% |
| QQ | 29.9% | 37.7% |
| 抖音 | 28.6% | 35.0% |
| 哔哩哔哩 | 28.6% | 38.3% |

降幅为负表示耗时中位数上升。浏览器测试未测量内存分配量。

</details>

DEX 按需读取会避免为未选中的字段创建临时对象。浏览器会批量读取小型 ZIP 文件头，限制探测 DEX 文件头时的预读量，并减少与浏览器交互时的数据复制。P50、P95、分配量、具体查询和测量限制见[配对测试记录](benchmarks/market/comparisons.md)。

### 重复读取 Basic 清单

两种方式都复用打开的归档及其 ZIP 索引。命中缓存后，无需再读取或解压数据。未缓存的读取以毫秒计，缓存命中以微秒计。每种配置预热 7 次，采样 31 次。

**未缓存的读取（毫秒）**

| APK | Pixel 9a<br/>P50 | Pixel 9a<br/>P95 | Apple M2 Pro｜JVM<br/>P50 | Apple M2 Pro｜JVM<br/>P95 |
| --- | ---: | ---: | ---: | ---: |
| 微信 | 2.35 | 5.26 | 1.03 | 1.07 |
| QQ | 1.56 | 1.95 | 0.76 | 0.83 |
| 抖音 | 2.37 | 4.05 | 1.17 | 1.29 |
| 哔哩哔哩 | 1.48 | 2.10 | 0.69 | 0.78 |

**命中缓存（微秒）**

| APK | Pixel 9a<br/>P50 | Pixel 9a<br/>P95 | Apple M2 Pro｜JVM<br/>P50 | Apple M2 Pro｜JVM<br/>P95 |
| --- | ---: | ---: | ---: | ---: |
| 微信 | 14.24 | 68.69 | 1.75 | 3.08 |
| QQ | 8.22 | 37.68 | 4.54 | 9.50 |
| 抖音 | 10.09 | 29.30 | 2.83 | 16.88 |
| 哔哩哔哩 | 7.08 | 30.96 | 2.96 | 9.88 |

[基准测试指南](benchmarks/market/README.md)包含输入文件的哈希值、复现步骤、内存使用情况和历史基线。[原始 CSV](benchmarks/market/results.csv) 包含耗时、字节数和内存分配计数。[R8 对比](benchmarks/README.md#r8-size-for-the-same-consumer)单独测量了 Release 版本的代码体积。

## 功能范围

kapk 只读取文件，不安装、修改或重新打包 APK，也不验证 APK 的数字签名。指令读取器只提取静态引用，库不会执行归档中的代码。
