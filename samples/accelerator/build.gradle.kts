plugins {
    kotlin("multiplatform") version "2.5.0" apply false
    id("com.android.application") version "9.5.3"
}

val dependencyVersion = providers.gradleProperty("kapkVersion").orNull?.let { ":$it" }.orEmpty()

val benchmark = providers.gradleProperty("benchmark").isPresent

kotlin { jvmToolchain(25) }

android {
    namespace = "dev.kapk.probe"
    compileSdk = 36
    defaultConfig {
        applicationId = namespace
        minSdk = 24
        targetSdk = 36
        versionCode = 1
        versionName = "1"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    if (benchmark) {
        sourceSets.getByName("main").kotlin.directories.add("../../benchmarks/libdeflate")
    }
    flavorDimensions += "backend"
    productFlavors {
        create("plain") { dimension = "backend"; applicationIdSuffix = ".plain" }
        create("accelerated") { dimension = "backend"; applicationIdSuffix = ".accelerated" }
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            if (benchmark) proguardFile("benchmark.pro")
            signingConfig = signingConfigs.getByName("debug")
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
        }
    }
    if (providers.gradleProperty("omitNative").isPresent) {
        packaging.jniLibs.excludes += "**/libkapk_deflate.so"
    }
}

dependencies {
    implementation("io.github.libchecker:kapk$dependencyVersion")
    "acceleratedImplementation"("io.github.libchecker:kapk-libdeflate$dependencyVersion")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
}
