@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.libchecker.kapk.io

import org.khronos.webgl.Int8Array
import org.khronos.webgl.set
import org.w3c.files.Blob

private fun blobOf(bytes: Int8Array): Blob = js("new Blob([bytes])")

internal actual suspend fun withFixture(bytes: ByteArray, test: suspend (ArchiveSource) -> Unit) {
    val data = Int8Array(bytes.size)
    for (i in bytes.indices) data[i] = bytes[i]
    BlobArchiveSource(blobOf(data)).use { test(it) }
}
