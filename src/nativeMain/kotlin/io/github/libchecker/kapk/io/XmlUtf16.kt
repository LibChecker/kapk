@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.libchecker.kapk.io

import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned

// All supported Native targets store Char as a little-endian UTF-16 code unit.
internal actual fun decodeUtf16(bytes: ByteArray, start: Int, chars: Int): String? {
    val result = CharArray(chars)
    bytes.usePinned { src ->
        result.usePinned { dst ->
            platform.posix.memcpy(dst.addressOf(0), src.addressOf(start), (2 * chars).toULong())
        }
    }
    return result.concatToString()
}
