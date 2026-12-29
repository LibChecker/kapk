package io.github.libchecker.kapk

import kotlin.test.*

class Lz4BlockTest {
    @Test fun overlappingMatchAndLongLiteral() {
        val encoded = byteArrayOf(0x35, 97, 98, 99, 3, 0, 0x50) + "12345".encodeToByteArray()
        val result = ByteArray(17)
        Lz4Block.decodeInto(encoded, result)
        assertEquals("abcabcabcabc12345", result.decodeToString())
        val literal = ByteArray(270) { it.toByte() }
        val output = ByteArray(270)
        Lz4Block.decodeInto(byteArrayOf(-16, -1, 0) + literal, output)
        assertContentEquals(literal, output)
        Lz4Block.decodeInto(byteArrayOf(0), byteArrayOf())
    }

    @Test fun invalidDistancesSizesAndTruncation() {
        for (bad in listOf(
            byteArrayOf(), byteArrayOf(0), byteArrayOf(0x10), byteArrayOf(-16),
            byteArrayOf(0, 0, 0, 0), byteArrayOf(0, 1, 0, 0), byteArrayOf(0x10, 1, 1),
            byteArrayOf(0x1f, 1, 1, 0, -1), byteArrayOf(0x60, 1, 2, 3, 4, 5, 6),
            byteArrayOf(0x10, 1, 1, 0), byteArrayOf(0x51, 1, 2, 3, 4, 5),
        )) assertFailsWith<IllegalArgumentException> { Lz4Block.decodeInto(bad, ByteArray(5)) }
    }
}
