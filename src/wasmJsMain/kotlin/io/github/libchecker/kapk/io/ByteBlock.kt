@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.libchecker.kapk.io

import org.khronos.webgl.DataView
import org.khronos.webgl.Int8Array
import org.khronos.webgl.get

/** Move four bytes per interop call, with an explicit byte order and a short tail. */
internal actual fun Int8Array.asBlock(): ByteArray {
    val size = length
    val bytes = ByteArray(size)
    val data = DataView(buffer, byteOffset, size)
    var i = 0
    while (i <= size - 4) {
        val word = data.getInt32(i, true)
        bytes[i++] = word.toByte()
        bytes[i++] = (word ushr 8).toByte()
        bytes[i++] = (word ushr 16).toByte()
        bytes[i++] = (word ushr 24).toByte()
    }
    while (i < size) {
        bytes[i] = this[i]
        i++
    }
    return bytes
}
