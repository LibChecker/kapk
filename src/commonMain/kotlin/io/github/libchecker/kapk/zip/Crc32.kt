package io.github.libchecker.kapk.zip

internal class Crc32 {
    private var state = -1
    val value get() = state.inv().toLong() and MAX32

    fun update(bytes: ByteArray) {
        var crc = state
        for (byte in bytes) crc = (crc ushr 8) xor table[(crc xor byte.toInt()) and 255]
        state = crc
    }

    private companion object {
        val table = IntArray(256) { seed ->
            var n = seed
            repeat(8) { n = (n ushr 1) xor (if (n and 1 == 0) 0 else 0xedb88320.toInt()) }
            n
        }
    }
}
