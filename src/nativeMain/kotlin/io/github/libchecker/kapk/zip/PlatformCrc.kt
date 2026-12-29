@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.libchecker.kapk.zip

import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import platform.zlib.crc32 as updateCrc

@OptIn(kotlinx.cinterop.UnsafeNumber::class)
internal actual fun crc32(): Checksum = object : Checksum {
    // zlib uses unsigned long, which is 32 bits on Windows and 64 on our Unix targets.
    private var state = 0u
    override val value get() = state.toLong()

    override fun update(bytes: ByteArray, offset: Int, count: Int) {
        require(offset >= 0 && count >= 0 && offset <= bytes.size - count)
        if (count == 0) return
        state = bytes.usePinned {
            updateCrc(state.convert(), it.addressOf(offset).reinterpret(), count.toUInt()).convert<UInt>()
        }
    }
}
