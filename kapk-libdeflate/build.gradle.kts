@file:OptIn(org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi::class)

import org.jetbrains.kotlin.gradle.plugin.mpp.apple.XCFramework
import com.android.build.api.variant.KotlinMultiplatformAndroidComponentsExtension

plugins {
    kotlin("multiplatform")
    id("com.android.kotlin.multiplatform.library")
    `maven-publish`
}

group = rootProject.group
version = rootProject.version

val python = if (System.getProperty("os.name").startsWith("Windows")) "python" else "python3"
val prepareDecoder = tasks.register<Exec>("prepareDecoder") {
    inputs.files("native/prepare.py", "native/progress.patch")
    inputs.file("src/commonMain/resources/META-INF/LICENSE-libdeflate")
    outputs.dir(layout.buildDirectory.dir("libdeflate-1.27"))
    commandLine(python, "native/prepare.py")
}

abstract class BuildJni : Exec() {
    @get:OutputDirectory abstract val libraries: DirectoryProperty
}

val androidMinSdk = 24
val androidBinaries = tasks.register<BuildJni>("androidBinaries") {
    dependsOn(prepareDecoder)
    inputs.dir("native")
    inputs.files(prepareDecoder)
    inputs.property("minSdk", androidMinSdk)
    libraries.set(layout.buildDirectory.dir("generated/androidJni"))
    commandLine(python, "native/build.py", "android", libraries.get().asFile, androidMinSdk.toString())
}

val jvmBinaries = tasks.register<Exec>("jvmBinaries") {
    val dest = layout.buildDirectory.dir("generated/jvmJni")
    val javaHome = javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(25)) }
        .get().metadata.installationPath.asFile
    inputs.files(prepareDecoder)
    inputs.dir("native")
    inputs.property("host", System.getProperty("os.name"))
    inputs.dir(javaHome.resolve("include"))
    outputs.dir(dest)
    commandLine(python, "native/build.py", "jvm", dest.get().asFile, javaHome)
}

extensions.configure<KotlinMultiplatformAndroidComponentsExtension> {
    onVariants { variant ->
        checkNotNull(variant.sources.jniLibs).addGeneratedSourceDirectory(androidBinaries, BuildJni::libraries)
    }
}

kotlin {
    jvmToolchain(25)
    android {
        namespace = "io.github.libchecker.kapk.libdeflate"
        compileSdk = 36
        minSdk = androidMinSdk
        compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        optimization.consumerKeepRules.files.add(file("consumer-rules.pro"))
    }
    jvm {
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
            freeCompilerArgs.add("-Xjdk-release=17")
        }
    }
    js {
        useEsModules()
        browser { testTask { useKarma { useChromeHeadless() } } }
    }
    wasmJs {
        browser { testTask { useKarma { useChromeHeadless() } } }
    }
    val apple = XCFramework("Kapk")
    val device = iosArm64()
    val simulator = iosSimulatorArm64()
    listOf(device, simulator).forEach { target ->
        target.binaries.framework {
            baseName = "Kapk"
            isStatic = true
            binaryOption("bundleId", "io.github.libchecker.kapk")
            export(project(":"))
            apple.add(this)
        }
    }
    listOf(macosArm64(), device, simulator, linuxArm64(), linuxX64(), mingwX64()).forEach { target ->
        val id = target.name
        val directory = layout.buildDirectory.dir("static/$id")
        val buildDecoder = tasks.register<Exec>("buildDecoder" + id.replaceFirstChar { it.uppercase() }) {
            inputs.files(prepareDecoder)
            inputs.dir("native")
            outputs.dir(directory)
            commandLine(python, "native/build.py", "static", directory.get().asFile, id)
        }
        val binding = target.compilations.getByName("main").cinterops.create("decoder") {
            includeDirs("native")
            extraOpts("-libraryPath", directory.get().asFile.absolutePath, "-staticLibrary", "libkapk_deflate.a")
        }
        tasks.named(binding.interopProcessingTaskName) {
            inputs.files(buildDecoder)
        }
    }
    applyDefaultHierarchyTemplate {
        common {
            group("native") { withNative() }
            group("web") {
                withJs()
                withWasmJs()
            }
            group("java") {
                withJvm()
                withCompilations { it.target.name == "android" }
            }
        }
    }
    sourceSets {
        commonMain.dependencies { api(project(":")) }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
        }
        if (providers.gradleProperty("kapk.decoderBenchmark").isPresent) {
            jvmTest { kotlin.srcDir("../benchmarks/libdeflate-jvm") }
        }
        jvmMain {
            resources.srcDir(jvmBinaries)
        }
    }
}

tasks.named<Jar>("jvmJar") {
    from("consumer-rules.pro") {
        into("META-INF/proguard")
        rename { "kapk-libdeflate.pro" }
    }
}

if (providers.gradleProperty("kapk.decoderBenchmark").isPresent) {
    val regularTests = tasks.named<Test>("jvmTest") {
        exclude("**/DecoderBenchmark.class")
    }
    tasks.register<Test>("decoderBenchmark") {
        group = "verification"
        description = "Compare system and optional full reads using the local market APKs."
        testClassesDirs = regularTests.get().testClassesDirs
        classpath = regularTests.get().classpath
        include("**/DecoderBenchmark.class")
        maxHeapSize = "1g"
        testLogging.showStandardStreams = true
        systemProperty("kapk.marketInputs", rootProject.layout.buildDirectory.dir("market-benchmark/inputs").get().asFile)
    }
}
