@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.libchecker.kapk.zip

import kotlinx.cinterop.addressOf
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import platform.zlib.crc32 as updateCrc

internal actual fun crc32(): Checksum = object : Checksum {
    private var state = 0uL
    override val value get() = state.toLong()

    override fun update(bytes: ByteArray, offset: Int, count: Int) {
        require(offset >= 0 && count >= 0 && offset <= bytes.size - count)
        if (count == 0) return
        state = bytes.usePinned {
            updateCrc(state, it.addressOf(offset).reinterpret(), count.toUInt())
        }
    }
}
