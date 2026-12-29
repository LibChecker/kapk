@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.libchecker.kapk.io

import org.khronos.webgl.DataView
import org.khronos.webgl.Int8Array
import org.khronos.webgl.get

internal actual fun Int8Array.asBlock(): ByteArray =
    ByteArray(length).also { copyBlock(0, it, 0, length) }

/** Move four bytes per interop call, with an explicit byte order and a short tail. */
internal actual fun Int8Array.copyBlock(start: Int, target: ByteArray, offset: Int, count: Int) {
    val data = DataView(buffer, byteOffset + start, count)
    var i = 0
    var dst = offset
    while (i <= count - 4) {
        val word = data.getInt32(i, true)
        target[dst++] = word.toByte()
        target[dst++] = (word ushr 8).toByte()
        target[dst++] = (word ushr 16).toByte()
        target[dst++] = (word ushr 24).toByte()
        i += 4
    }
    while (i < count) target[dst++] = this[start + i++]
}
