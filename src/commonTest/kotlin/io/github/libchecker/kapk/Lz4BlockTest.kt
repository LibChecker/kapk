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

    @Test fun matchAndLiteralCrossHistoryAndInputBoundaries() {
        val literal = ByteArray(65530) { (it * 13).toByte() }
        val packed = byteArrayOf(0xff.toByte()) + ByteArray(256) { -1 } + byteArrayOf(235.toByte()) +
            literal + byteArrayOf(7, 0, 24, 0x50, 1, 2, 3, 4, 5)
        val expected = literal + ByteArray(43) { literal[literal.size - 7 + it % 7] } + byteArrayOf(1, 2, 3, 4, 5)
        val decoded = ByteArray(expected.size)
        Lz4Block.decodeInto(packed, decoded)
        assertContentEquals(expected, decoded)
        val range = ByteArray(34)
        var at = 0
        Lz4Block.copy(packed.size, decoded.size, 65527, range, 1, 32) { bytes, n ->
            packed.copyInto(bytes, 0, at, at + n)
            at += n
        }
        assertContentEquals(byteArrayOf(0) + expected.copyOfRange(65527, 65559) + byteArrayOf(0), range)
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
