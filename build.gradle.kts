@file:OptIn(org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi::class)

plugins {
    kotlin("multiplatform") version "2.5.0"
    id("com.android.kotlin.multiplatform.library") version "9.5.3"
}

kotlin {
    android {
        namespace = "io.github.libchecker.kapk"
        compileSdk = 36
        minSdk = 26
        withHostTest {}
        withDeviceTestBuilder {
            sourceSetTreeName = "test"
        }.configure {
            instrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        }
    }
    jvm()
    macosArm64()
    js {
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
                withMacosArm64()
            }
        }
    }

    sourceSets {
        webMain.dependencies { implementation("org.jetbrains.kotlinx:kotlinx-browser:0.6.1") }
        commonMain.dependencies {
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
        }
        named("localMain") {
            dependencies { implementation("com.squareup.okio:okio:3.18.2") }
        }
        named("androidDeviceTest") {
            dependencies { implementation("androidx.test:runner:1.7.0") }
        }
    }
}
