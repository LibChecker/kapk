package io.github.libchecker.kapk.zip

internal interface Checksum {
    val value: Long
    fun update(bytes: ByteArray, offset: Int = 0, count: Int = bytes.size - offset)
}

internal expect fun crc32(): Checksum

internal class Crc32 : Checksum {
    private var state = -1
    override val value get() = state.inv().toLong() and MAX32

    override fun update(bytes: ByteArray, offset: Int, count: Int) {
        require(offset >= 0 && count >= 0 && offset <= bytes.size - count)
        var crc = state
        for (i in offset until offset + count) crc = (crc ushr 8) xor table[(crc xor bytes[i].toInt()) and 255]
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
