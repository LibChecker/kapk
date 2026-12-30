@file:OptIn(org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi::class)

import org.jetbrains.kotlin.gradle.plugin.mpp.apple.XCFramework

plugins {
    kotlin("multiplatform") version "2.5.0"
    id("com.android.kotlin.multiplatform.library") version "9.5.3"
    `maven-publish`
}

group = "io.github.libchecker"

allprojects {
    pluginManager.withPlugin("maven-publish") {
        val moduleName = project.name
        extensions.configure<PublishingExtension> {
            repositories {
                maven {
                    name = "githubPackages"
                    url = uri("https://maven.pkg.github.com/libchecker/kapk")
                    credentials(PasswordCredentials::class)
                }
            }
            publications.withType<MavenPublication>().configureEach {
                pom {
                    name.set(moduleName)
                    description.set(
                        if (moduleName == "kapk") "A read-only APK parser for Kotlin Multiplatform"
                        else "Optional native DEFLATE acceleration for kapk",
                    )
                    url.set("https://github.com/LibChecker/kapk")
                    scm {
                        url.set("https://github.com/LibChecker/kapk")
                        connection.set("scm:git:https://github.com/LibChecker/kapk.git")
                    }
                }
            }
        }
        // Publish each module's root only after its platform artifacts are available.
        val uploads = tasks.withType<PublishToMavenRepository>().matching {
            it.name.endsWith("ToGithubPackagesRepository")
        }
        uploads.configureEach {
            if (name == "publishKotlinMultiplatformPublicationToGithubPackagesRepository") {
                mustRunAfter(uploads.matching { it != this })
            }
        }
    }
}

val marketBenchmark = providers.gradleProperty("kapk.marketBenchmark").orNull

kotlin {
    jvmToolchain(25)
    android {
        namespace = "io.github.libchecker.kapk"
        compileSdk = 36
        minSdk = 24
        compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        withHostTest {}
        withDeviceTestBuilder {
            sourceSetTreeName = "test"
        }.configure {
            instrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        }
    }
    jvm {
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
            freeCompilerArgs.add("-Xjdk-release=17")
        }
    }
    macosArm64()
    val apple = XCFramework("Kapk")
    listOf(iosArm64(), iosSimulatorArm64()).forEach { target ->
        target.binaries.framework {
            baseName = "Kapk"
            isStatic = true
            binaryOption("bundleId", "io.github.libchecker.kapk")
            apple.add(this)
        }
    }
    linuxArm64()
    linuxX64()
    mingwX64()
    js {
        useEsModules()
        binaries.library()
        generateTypeScriptDefinitions()
        browser {
            testTask { useKarma { useChromeHeadless() } }
        }
    }
    wasmJs {
        browser {
            testTask { useKarma { useChromeHeadless() } }
        }
    }

    applyDefaultHierarchyTemplate {
        common {
            group("local") {
                group("java") {
                    withJvm()
                    withCompilations { it.target.name == "android" }
                }
                group("native") { withNative() }
            }
        }
    }

    val comparison = providers.gradleProperty("kapk.compare").orNull
    val dexBenchmark = providers.gradleProperty("kapk.dexBenchmark").isPresent
    val checkBundle = providers.gradleProperty("kapk.bundleCheck").isPresent
    sourceSets {
        if (checkBundle) jvmTest { kotlin.srcDir("benchmarks/bundle") }
        if (marketBenchmark != null) {
            if (marketBenchmark == "migration") {
                named("javaTest") {
                    kotlin.srcDir("benchmarks/market/elf/shared")
                    dependencies { implementation(files("build/market-benchmark/elf-reference/reader.jar")) }
                }
                jvmTest { kotlin.srcDir("benchmarks/market/elf/jvm") }
                named("androidDeviceTest") { kotlin.srcDir("benchmarks/market/elf/android") }
            }
            named("javaTest") { kotlin.srcDir("benchmarks/market/shared") }
            jvmTest { kotlin.srcDir("benchmarks/market/jvm") }
            named("androidDeviceTest") { kotlin.srcDir("benchmarks/market/android") }
        }
        jsMain.dependencies { npmDev("webpack", "5.111.1") }
        webMain.dependencies { api("org.jetbrains.kotlinx:kotlinx-browser:0.6.1") }
        commonMain.dependencies {
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
            implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
        }
        named("localMain") {
            dependencies { implementation("com.squareup.okio:okio:3.19.0") }
        }
        named("androidDeviceTest") {
            dependencies { implementation("androidx.test:runner:1.7.0") }
            if (dexBenchmark) {
                kotlin.srcDir("benchmarks/dex")
                resources.srcDir(layout.buildDirectory.dir("dex-benchmark/resources"))
            }
            if (comparison != null) {
                require(comparison.matches(Regex("[a-f0-9]{40}")))
                val reference = layout.buildDirectory.dir("compare/$comparison")
                kotlin.srcDir("benchmarks/android")
                kotlin.srcDir(reference.map { it.dir("kotlin") })
                dependencies {
                    implementation(files(reference.map { it.file("axml.jar") }))
                    implementation("androidx.collection:collection:1.7.0")
                    implementation("androidx.core:core:1.20.0")
                    implementation("com.jakewharton.timber:timber:5.0.1")
                    implementation("org.jetbrains.kotlinx:kotlinx-serialization-core:1.13.0")
                    implementation("org.apache.commons:commons-compress:1.28.0")
                    implementation("org.slf4j:slf4j-api:2.0.20")
                }
            }
        }
    }
}

if (marketBenchmark != null) {
    tasks.named<Test>("jvmTest") {
        maxHeapSize = "1g"
        testLogging.showStandardStreams = true
        systemProperty("kapk.marketBenchmark", marketBenchmark)
        systemProperty("kapk.marketInputs", layout.buildDirectory.dir("market-benchmark/inputs").get().asFile.path)
    }
}

tasks.register<Exec>("packJsSdk") {
    group = "build"
    description = "Bundle the browser SDK and pack a local npm tarball."
    dependsOn("jsBrowserProductionLibraryDistribution", "jsProductionLibraryValidateGeneratedByCompilerTypeScript")
    inputs.dir(layout.buildDirectory.dir("dist/js/productionLibrary"))
    inputs.files(fileTree("sdk") { exclude("apple/**", "checks/**") })
    outputs.dir(layout.buildDirectory.dir("sdk"))
    outputs.file(layout.buildDirectory.file("libchecker-kapk-0.0.0-dev.tgz"))
    commandLine("node", "sdk/build.mjs")
}
