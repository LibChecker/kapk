package io.github.libchecker.kapk

import io.github.libchecker.kapk.binary.DexBuffer
import io.github.libchecker.kapk.binary.DexPageInput
import io.github.libchecker.kapk.binary.MemoryInput
import io.github.libchecker.kapk.io.BufferedArchiveSource
import io.github.libchecker.kapk.zip.ZipFixture
import io.github.libchecker.kapk.zip.patch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlin.test.*

class DexBufferTest {
    private val query = dexScanQuery {
        group("call") { calls("dev.kapk.fixture.Calls", "used") }
        annotations("kotlin.Metadata") { elements("mv") }
        stringPrefix("~~R8")
    }

    @Test fun decreasingSizesDoNotExposeThePreviousDex() = runTest {
        val large = annotatedDex()
        val small = dexFixture()
        val zip = ZipFixture(member("classes.dex", large, true), member("classes2.dex", small, true))
        Apk.open(zip.bytes).use { apk ->
            val buffer = DexBuffer(apk)
            val entries = apk.entries().getOrThrow()
            buffer.read(entries[0])
            val input = buffer.read(entries[1])
            assertContentEquals(small, input.read(0, small.size).readBytes(small.size))
            assertFailsWith<IllegalArgumentException> { input.read(small.size.toLong(), 1) }
            assertFailsWith<IllegalArgumentException> { input.read(small.size - 1L, 2) }
        }
    }

    @Test fun storedProjectionUsesOneBoundedWorkspaceAndNoInflationQuota() = runTest {
        val large = annotatedDex()
        val small = dexFixture()
        val zip = ZipFixture(member("classes.dex", large), member("classes2.dex", small)).bytes
        val options = ApkOptions(outputBytes = 0, maxBufferBytes = large.size)
        val result = Apk.open(zip, options).use { apk ->
            val buffer = DexBuffer(apk)
            val (first, second) = apk.entries().getOrThrow()
            assertIs<DexPageInput>(buffer.read(first))
            val before = apk.session.budget.inputLeft
            assertIs<MemoryInput>(buffer.read(first, dense = true))
            val input = buffer.read(second, dense = true)
            assertIs<MemoryInput>(input)
            assertEquals((large.size + small.size).toLong(), before - apk.session.budget.inputLeft)
            assertEquals(0L, apk.session.budget.outputLeft)
            assertContentEquals(small, input.read(0, small.size).readBytes(small.size))
            assertFailsWith<IllegalArgumentException> { input.read(small.size.toLong(), 1) }
            apk.scanDex(query).getOrThrow()
        }
        for (limited in listOf(options.copy(maxBufferBytes = 0), options.copy(inputBytes = zip.size.toLong()))) {
            Apk.open(zip, limited).use { apk ->
                val entry = apk.entries().getOrThrow().first()
                assertIs<DexPageInput>(DexBuffer(apk).read(entry, dense = true))
                assertEquals(result, apk.scanDex(query).getOrThrow())
            }
        }
        val source = object : RandomAccessSource {
            override val size = zip.size.toLong()
            override suspend fun readAt(offset: Long, count: Int) = zip.copyOfRange(offset.toInt(), offset.toInt() + count)
        }
        Apk.borrow(source, options).use { apk ->
            val entry = apk.entries().getOrThrow().first()
            assertIs<DexPageInput>(DexBuffer(apk).read(entry, dense = true))
            assertEquals(result, apk.scanDex(query).getOrThrow())
        }
    }

    @Test fun failedDenseReadKeepsItsChargeAndReleasesTheSessionLock() = runTest {
        val data = annotatedDex()
        val zip = ZipFixture(member("classes.dex", data)).bytes
        val stop = CancellationException("read interrupted")
        val source = object : BufferedArchiveSource {
            override val size = zip.size.toLong()
            override suspend fun readAt(offset: Long, count: Int) = zip.copyOfRange(offset.toInt(), offset.toInt() + count)
            override suspend fun readInto(offset: Long, destination: ByteArray, count: Int) = throw stop
            override suspend fun inflateTo(offset: Long, count: Long, emit: suspend (ByteArray) -> Unit) = error("not compressed")
            override fun close() = Unit
        }
        Apk.openOwned(source, ApkOptions()).use { apk ->
            val entry = apk.entries().getOrThrow().first()
            val before = apk.session.budget.inputLeft
            assertSame(stop, assertFailsWith<CancellationException> { apk.scanDex(query) })
            assertEquals(data.size.toLong(), before - apk.session.budget.inputLeft)
            assertIs<DexPageInput>(DexBuffer(apk).read(entry))
            apk.openDex().getOrThrow().close()
        }
    }

    @Test fun parallelQueriesAndStandaloneViewsNeverShareWritableBytes() = runTest {
        val dex = annotatedDex()
        val zip = ZipFixture(
            member("classes.dex", dex, true), member("classes2.dex", dexFixture(), true),
            member("classes3.dex", dex), member("classes4.dex", dex, true),
        )
        Apk.open(zip.bytes).use { apk ->
            val expected = apk.scanDex(query).getOrThrow()
            assertEquals(4, expected.files.size)
            assertEquals(3, expected.files.sumOf { it.result.annotations.size })
            apk.openDex().getOrThrow().use { standalone ->
                val before = standalone.scan(query).getOrThrow()
                val tasks = List(4) { async { apk.scanDex(query).getOrThrow() } }
                val seen = mutableListOf<DexView>()
                apk.visitDexFiles { _, view ->
                    seen.lastOrNull()?.let { old -> assertFailsWith<IllegalStateException> { old.stringAt(0) } }
                    seen += view
                    yield()
                    assertEquals(before, standalone.scan(query).getOrThrow())
                    DexFileVisit.CONTINUE
                }.getOrThrow()
                tasks.awaitAll().forEach { assertEquals(expected, it) }
            }
        }
    }

    @Test fun invalidCrcAndOversizedEntriesDoNotHideLaterEvidence() = runTest {
        val small = dexFixture()
        val large = annotatedDex()
        val first = member("classes.dex", small, true)
        val fixture = ZipFixture(first, member("classes2.dex", large, true), member("classes3.dex", small, true))
        val last = first.local().size - 1
        val bytes = fixture.bytes.patch(last, (fixture.bytes[last].toInt() xor 1).toLong(), 1)
        Apk.open(bytes, ApkOptions(maxBufferBytes = small.size)).use { apk ->
            val result = apk.scanDex(query)
            assertTrue(result.isPartial)
            assertEquals(listOf(IssueKind.INTEGRITY, IssueKind.BUDGET), result.issues.map { it.kind })
            assertEquals("classes3.dex", result.valueOrNull()!!.files.single().file.path)
            assertEquals(IssueKind.INTEGRITY, apk.readEntry("classes.dex").issues.single().kind)
            assertEquals(IssueKind.BUDGET, apk.readEntry("classes2.dex").issues.single().kind)
        }
    }

    @Test fun noPrefetchForEarlyStopAndCustomInputRemainsBounded() = runTest {
        val dex = annotatedDex()
        val bytes = ZipFixture(member("classes.dex", dex, true), member("classes2.dex", dex, true)).bytes
        val source = object : RandomAccessSource {
            override val size = bytes.size.toLong()
            override suspend fun readAt(offset: Long, count: Int) = bytes.copyOfRange(offset.toInt(), offset.toInt() + count)
        }
        Apk.borrow(source, ApkOptions(outputBytes = dex.size.toLong())).use { apk ->
            val result = apk.scanDex { group("call") { className("dev.kapk.fixture.Calls") } }.getOrThrow()
            assertEquals(DexFilesVisited(1, 1, true), result.visited)
            assertEquals(0L, apk.session.budget.outputLeft)
        }
        Apk.borrow(source, ApkOptions(maxBufferBytes = dex.size)).use { apk ->
            // The stored DEFLATE block has a five-byte header beyond the uncompressed length.
            assertTrue(apk.scanDex(query).issues.all { it.kind == IssueKind.BUDGET })
            assertEquals(IssueKind.BUDGET, apk.openDex().issues.single().kind)
        }
    }
}
