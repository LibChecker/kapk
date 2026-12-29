package io.github.libchecker.kapk.libdeflate

import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Extract only this runtime's resource into a fresh directory private to this user. */
internal actual fun loadDecoder() {
    val os = System.getProperty("os.name").lowercase()
    val family = when {
        os.startsWith("mac") -> "macos"
        os.startsWith("windows") -> "windows"
        os.startsWith("linux") -> "linux"
        else -> throw UnsatisfiedLinkError("No kapk decoder for $os")
    }
    val arch = when (val value = System.getProperty("os.arch").lowercase()) {
        "amd64", "x86_64" -> "amd64"
        "aarch64", "arm64" -> "aarch64"
        else -> throw UnsatisfiedLinkError("No kapk decoder for $value")
    }
    val name = System.mapLibraryName("kapk_deflate")
    val resource = "/io/github/libchecker/kapk/natives/$family-$arch/$name"
    val stream = NativeBridge::class.java.getResourceAsStream(resource)
        ?: throw UnsatisfiedLinkError("Missing $resource")
    stream.use {
        val directory = Files.createTempDirectory("kapk-")
        val file = directory.resolve(name)
        directory.toFile().deleteOnExit()
        file.toFile().deleteOnExit()
        Files.copy(it, file, StandardCopyOption.REPLACE_EXISTING)
        System.load(file.toAbsolutePath().toString())
    }
}
