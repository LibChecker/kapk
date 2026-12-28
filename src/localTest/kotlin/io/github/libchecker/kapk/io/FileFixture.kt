package io.github.libchecker.kapk.io

import kotlin.random.Random
import okio.FileSystem

internal actual suspend fun withFixture(bytes: ByteArray, test: suspend (ArchiveSource) -> Unit) {
    val fs = FileSystem.SYSTEM
    val path = FileSystem.SYSTEM_TEMPORARY_DIRECTORY / "kapk-${Random.nextLong()}.bin"
    fs.write(path, mustCreate = true) { write(bytes) }
    try {
        FileArchiveSource(fs, path).use { test(it) }
    } finally {
        fs.delete(path)
    }
}
