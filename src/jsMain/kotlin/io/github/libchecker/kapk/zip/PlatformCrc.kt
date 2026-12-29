package io.github.libchecker.kapk.zip

internal actual fun crc32(): Checksum = JsCrc32()

/** The eight tables give each byte's contribution after the remaining zero bytes. */
private class JsCrc32 : Checksum {
    private var state = -1
    override val value get() = state.inv().toLong() and MAX32

    override fun update(bytes: ByteArray, offset: Int, count: Int) {
        require(offset >= 0 && count >= 0 && offset <= bytes.size - count)
        var crc = state
        var i = offset
        val end = offset + count
        val t = tables
        while (i <= end - 8) {
            crc = t[1792 + ((crc xor bytes[i].toInt()) and 255)] xor
                t[1536 + (((crc ushr 8) xor bytes[i + 1].toInt()) and 255)] xor
                t[1280 + (((crc ushr 16) xor bytes[i + 2].toInt()) and 255)] xor
                t[1024 + (((crc ushr 24) xor bytes[i + 3].toInt()) and 255)] xor
                t[768 + (bytes[i + 4].toInt() and 255)] xor
                t[512 + (bytes[i + 5].toInt() and 255)] xor
                t[256 + (bytes[i + 6].toInt() and 255)] xor
                t[bytes[i + 7].toInt() and 255]
            i += 8
        }
        while (i < end) crc = (crc ushr 8) xor t[(crc xor bytes[i++].toInt()) and 255]
        state = crc
    }

    private companion object {
        val tables = IntArray(8 * 256).apply {
            for (seed in 0..255) {
                var c = seed
                for (slice in 0..7) {
                    repeat(8) { c = (c ushr 1) xor (if (c and 1 == 0) 0 else 0xedb88320.toInt()) }
                    this[slice * 256 + seed] = c
                }
            }
        }
    }
}
