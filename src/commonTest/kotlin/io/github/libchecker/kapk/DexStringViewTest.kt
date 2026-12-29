package io.github.libchecker.kapk

import io.github.libchecker.kapk.zip.patch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlin.test.*

class DexStringViewTest {
    private class Input(val bytes: ByteArray) : RandomAccessSource, AutoCloseable {
        override val size = bytes.size.toLong()
        var requested = 0L
        var closed = false
        var adjustment = 0
        var cancel = false

        override suspend fun readAt(offset: Long, count: Int): ByteArray {
            assertFalse(closed)
            assertTrue(offset >= 0 && count >= 0 && offset <= size - count)
            requested += count
            if (cancel) throw CancellationException()
            return bytes.copyOfRange(offset.toInt(), offset.toInt() + count + adjustment)
        }

        override fun close() {
            closed = true
        }
    }

    @Test fun borrowedQueriesMatchTheFullViewWithoutReadingTheWholeFile() = runTest {
        val source = Input(annotatedDex())
        val tag = "Lkotlin/Metadata;"
        val view = Dex.openStrings(source).getOrThrow()
        assertEquals(112L, source.requested)
        Dex.openOrThrow(source.bytes).use { full ->
            assertEquals(full.header, view.header)
            val index = assertNotNull(view.findString(tag).getOrThrow())
            assertEquals(full.findString(tag), view.findString(tag))
            assertEquals(tag, view.stringAt(index).getOrThrow())
            assertNull(view.stringAt(index, 5).getOrThrow())
            assertNull(view.findString("Lmissing/metadata;").getOrThrow())
            assertEquals(full.stringsWithPrefix("Lkotlin/"), view.stringsWithPrefix("Lkotlin/"))
            assertEquals(full.stringsWithPrefix("L", 14), view.stringsWithPrefix("L", 14))
        }
        assertTrue(source.requested < source.size)
        view.close()
        assertFalse(source.closed)
        assertFailsWith<IllegalStateException> { view.findString(tag) }
        source.close()
    }

    @Test fun reservesEachRequestBeforeIoAndPropagatesCancellation() = runTest {
        val source = Input(annotatedDex())
        assertEquals(IssueKind.BUDGET, Dex.openStrings(source, inputBytes = 111).issues.single().kind)
        assertEquals(0L, source.requested)
        for (adjustment in listOf(-1, 1)) {
            source.adjustment = 0
            Dex.openStrings(source, inputBytes = 116).getOrThrow().use {
                source.adjustment = adjustment
                assertEquals(IssueKind.IO, it.stringAt(0).issues.single().kind)
                assertEquals(IssueKind.BUDGET, it.stringAt(0).issues.single().kind)
            }
        }
        source.adjustment = 0
        Dex.openStrings(source, inputBytes = 116).getOrThrow().use {
            source.cancel = true
            assertFailsWith<CancellationException> { it.stringAt(0) }
            source.cancel = false
            assertEquals(IssueKind.BUDGET, it.stringAt(0).issues.single().kind)
        }
        assertEquals(348L, source.requested)
    }

    @Test fun attachedStringViewSharesTheBudgetAndLifetime() = runTest {
        val view = Dex.openOrThrow(annotatedDex(), limits = DexLimits(maxRecords = 1))
        val strings = view.strings
        assertEquals(listOf("Lkotlin/Metadata;"), view.stringsWithPrefix("Lkotlin/Metadata;").getOrThrow())
        assertEquals(IssueKind.BUDGET, strings.stringsWithPrefix("Lkotlin/Metadata;").issues.single().kind)
        strings.close()
        assertFailsWith<IllegalStateException> { view.stringAt(0) }
        val expired = Dex.openOrThrow(annotatedDex()).use { it.strings }
        assertFailsWith<IllegalStateException> { expired.findString("") }
    }

    @Test fun logicalHeadersUseAbsoluteOffsetsAndRejectTruncatedOrExtendedFiles() = runTest {
        fun segment(offset: Long, letter: Char): ByteArray {
            val bytes = ByteArray(128)
            "dex\n041\u0000".encodeToByteArray().copyInto(bytes)
            bytes[124] = 1
            bytes[125] = letter.code.toByte()
            return bytes.patch(32, 128).patch(36, 120).patch(40, 0x12345678)
                .patch(112, 256).patch(116, offset)
                .patch(56, 1).patch(60, offset + 120).patch(120, offset + 124)
        }
        val source = Input(segment(0, 'A') + segment(128, 'B'))
        for ((offset, value) in listOf(0L to "A", 128L to "B")) {
            Dex.openStrings(source, offset).getOrThrow().use {
                assertEquals(offset, it.header.headerOffset)
                assertEquals(256L, it.containerSize)
                assertEquals(value, it.stringAt(0).getOrThrow())
            }
        }
        val data = annotatedDex()
        val trailer = (data + byteArrayOf(1)).patch(32, data.size + 1L)
        for (bad in listOf(trailer, data.copyOf(111), data.patch(60, -1))) {
            assertEquals(IssueKind.MALFORMED, Dex.openStrings(Input(bad)).issues.single().kind)
        }
        val before = source.requested
        assertEquals(IssueKind.MALFORMED, Dex.openStrings(source, Long.MAX_VALUE).issues.single().kind)
        assertEquals(before, source.requested)
    }
}
