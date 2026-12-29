package io.github.libchecker.kapk

import io.github.libchecker.kapk.binary.binaryInput
import io.github.libchecker.kapk.zip.ZipFixture
import io.github.libchecker.kapk.zip.patch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlin.test.*

class BorrowedDexTest {
    @Test fun clippedWorkspaceCannotReadTailOrPreviousEntry() = runTest {
        val data = dexFixture()
        val buffer = data + annotatedDex()
        assertIs<ParseResult.Failure>(Dex.visitFiles(buffer) { error("whole buffer") })
        Dex.visitFiles(buffer, byteCount = data.size) {
            assertEquals(data.size.toLong(), it.containerSize)
            assertEquals(0L, it.trailingBytes)
            DexFileVisit.CONTINUE
        }.getOrThrow()
        val withTail = buffer.patch(32, buffer.size.toLong())
        assertIs<ParseResult.Failure>(Dex.tryOpen(withTail))
        assertIs<ParseResult.Failure>(Dex.visitFiles(withTail) { error("strict") })
        Dex.visitFiles(withTail, allowTrailingData = true) {
            assertEquals(buffer.size.toLong(), it.containerSize)
            assertEquals((buffer.size - data.size).toLong(), it.trailingBytes)
            DexFileVisit.CONTINUE
        }.getOrThrow()
        val table = data.binaryInput().read(60, 4).readU32Le().toInt()
        Dex.visitFiles(withTail.patch(table, data.size.toLong()), allowTrailingData = true) {
            assertEquals(IssueKind.MALFORMED, it.stringAt(0).issues.single().kind)
            DexFileVisit.CONTINUE
        }.getOrThrow()
        for (size in listOf(-1, 0, data.size - 1, withTail.size + 1)) {
            assertIs<ParseResult.Failure>(Dex.visitFiles(withTail, byteCount = size, allowTrailingData = true) {
                error("invalid size")
            })
        }
    }

    @Test fun logicalHeadersStayOrderedAndViewsExpireAfterEveryExit() = runTest {
        fun header(at: Long): ByteArray {
            val bytes = ByteArray(120)
            "dex\n041\u0000".encodeToByteArray().copyInto(bytes)
            return bytes.patch(32, 120).patch(36, 120).patch(40, 0x12345678).patch(112, 240).patch(116, at)
        }
        val bytes = header(0) + header(120)
        val views = mutableListOf<DexView>()
        val seen = Dex.visitFiles(bytes, allowTrailingData = true) {
            views.lastOrNull()?.let { prior -> assertFailsWith<IllegalStateException> { prior.stringAt(0) } }
            views.add(it)
            DexFileVisit.CONTINUE
        }.getOrThrow()
        assertEquals(DexFilesVisited(1, 2, false), seen)
        assertEquals(listOf(0L, 120L), views.map { it.header.headerOffset })
        assertFailsWith<IllegalStateException> { views.last().stringAt(0) }
        val limited = Dex.visitFiles(bytes, maxFiles = 1) { DexFileVisit.CONTINUE }
        assertEquals(IssueKind.BUDGET, limited.issues.single().kind)
        assertEquals(1, limited.valueOrNull()?.logicalFiles)
        val bad = bytes.patch(120, 0)
        assertTrue(Dex.visitFiles(bad) { DexFileVisit.CONTINUE }.isPartial)
        assertEquals(DexFilesVisited(1, 1, true), Dex.visitFiles(bad) { DexFileVisit.STOP }.getOrThrow())
        val failure = IllegalArgumentException("caller")
        assertSame(failure, assertFailsWith<IllegalArgumentException> {
            Dex.visitFiles(bytes) { views.add(it); throw failure }
        })
        assertFailsWith<IllegalStateException> { views.last().stringAt(0) }
        assertFailsWith<CancellationException> { Dex.visitFiles(bytes) { throw CancellationException() } }
    }

    @Test fun containerOffsetsAreAbsoluteButTypeAndStringIdsAreLocal() = runTest {
        fun segment(at: Long, descriptor: String): ByteArray {
            val bytes = ByteArray(176)
            "dex\n041\u0000".encodeToByteArray().copyInto(bytes)
            bytes[160] = descriptor.length.toByte()
            descriptor.encodeToByteArray().copyInto(bytes, 161)
            // Both class definitions use type 0 and string 0, with independent tables.
            return bytes.patch(32, 176).patch(36, 120).patch(40, 0x12345678)
                .patch(112, 352).patch(116, at)
                .patch(56, 1).patch(60, at + 120).patch(120, at + 160)
                .patch(64, 1).patch(68, at + 124)
                .patch(96, 1).patch(100, at + 128).patch(136, -1).patch(144, -1)
        }
        val bytes = segment(0, "Lpkg/First;") + segment(176, "Lpkg/Last;")
        val query = dexScanQuery {
            group("first") { className("pkg.First") }
            group("last") { className("pkg.Last") }
        }
        val owners = mutableListOf<String>()
        Dex.visitFiles(bytes, allowTrailingData = true) { view ->
            val hit = view.scan(query).getOrThrow().matches.values.single()
            assertEquals(view.stringAt(0).getOrThrow(), hit.owner)
            owners += hit.owner
            DexFileVisit.CONTINUE
        }.getOrThrow()
        assertEquals(listOf("Lpkg/First;", "Lpkg/Last;"), owners)
        for (deflated in listOf(false, true)) {
            Apk.open(ZipFixture(member("classes.dex", bytes, deflated)).bytes).use { apk ->
                val scan = apk.scanDex(query).getOrThrow()
                assertEquals(listOf(0L, 176L), scan.files.map { it.file.header.headerOffset })
                assertEquals(owners, scan.files.map { it.result.matches.values.single().owner })
            }
        }
    }

    @Test fun projectedAnnotationVisitorMatchesMaterializationAndPropagatesCallbackErrors() = runTest {
        Dex.tryOpen(annotatedDex()).getOrThrow().use { dex ->
            val query = DexAnnotationQuery(types = setOf("Lkotlin/Metadata;"), elements = setOf("mv"))
            val expected = dex.annotations(query).getOrThrow()
            val actual = mutableListOf<DexAnnotation>()
            dex.visitAnnotations(query) { actual.add(it) }.getOrThrow()
            assertTrue(actual.isNotEmpty())
            assertEquals(expected, actual)
            val failure = IllegalArgumentException("visitor")
            assertSame(failure, assertFailsWith<IllegalArgumentException> {
                dex.visitAnnotations(query) { throw failure }
            })
            assertFailsWith<CancellationException> { dex.visitAnnotations(query) { throw CancellationException() } }
        }
    }
}
