package io.github.libchecker.kapk.io

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class BinaryReaderTest {
    @Test
    fun decodesUnsignedLittleEndianFields() {
        val reader = BinaryReader("ff0180010203ff0123456789abcdef".hexToByteArray())
        assertEquals(255, reader.readU8())
        assertEquals(0x8001, reader.readU16Le())
        assertEquals(0xff030201L, reader.readU32Le())
        assertEquals(0xefcdab8967452301uL, reader.readU64Le())
        assertEquals(0, reader.remaining)
    }

    @Test
    fun childHasIndependentCursorAndCannotEscapeItsWindow() {
        val reader = BinaryReader(byteArrayOf(0, 1, 2, 3))
        reader.skip(1)
        val child = reader.readWindow(2)
        assertFailsWith<IllegalArgumentException> { child.readU32Le() }
        assertFailsWith<IllegalArgumentException> { child.skip(-1) }
        assertFailsWith<IllegalArgumentException> { child.seek(Int.MAX_VALUE) }
        assertEquals(0, child.position)
        assertEquals(0x0201, child.readU16Le())
        child.seek(0)
        assertContentEquals(byteArrayOf(1, 2), child.readBytes(2))
        assertFailsWith<IllegalArgumentException> { child.readU8() }
        assertEquals(3, reader.readU8())
    }

    @Test
    fun rejectsUnsignedOffsetsThatDoNotFitLong() {
        val reader = BinaryReader("ffffffffffffff7f0000000000000080".hexToByteArray())
        assertEquals(Long.MAX_VALUE, reader.readOffsetLe())
        assertFailsWith<IllegalArgumentException> { reader.readOffsetLe() }
    }
}
