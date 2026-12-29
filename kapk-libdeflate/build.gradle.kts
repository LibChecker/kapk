@file:OptIn(org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi::class)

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
    outputs.dir(layout.buildDirectory.dir("libdeflate-1.27"))
    commandLine(python, "native/prepare.py")
}

abstract class BuildJni : Exec() {
    @get:OutputDirectory abstract val libraries: DirectoryProperty
}

val androidBinaries = tasks.register<BuildJni>("androidBinaries") {
    dependsOn(prepareDecoder)
    inputs.dir("native")
    inputs.files(prepareDecoder)
    libraries.set(layout.buildDirectory.dir("generated/androidJni"))
    commandLine(python, "native/build.py", "android", libraries.get().asFile)
}

extensions.configure<KotlinMultiplatformAndroidComponentsExtension> {
    onVariants { variant ->
        checkNotNull(variant.sources.jniLibs).addGeneratedSourceDirectory(androidBinaries, BuildJni::libraries)
    }
}

kotlin {
    jvmToolchain(17)
    android {
        namespace = "io.github.libchecker.kapk.libdeflate"
        compileSdk = 36
        minSdk = 26
        compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        optimization.consumerKeepRules.files.add(file("consumer-rules.pro"))
    }
    jvm()
    applyDefaultHierarchyTemplate {
        common {
            group("java") {
                withJvm()
                withCompilations { it.target.name == "android" }
            }
        }
    }
    sourceSets {
        commonMain.dependencies { api(project(":")) }
        commonTest.dependencies { implementation(kotlin("test")) }
    }
}
