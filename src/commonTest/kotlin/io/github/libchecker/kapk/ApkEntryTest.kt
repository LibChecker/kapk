package io.github.libchecker.kapk

import io.github.libchecker.kapk.zip.Member
import io.github.libchecker.kapk.zip.ZipFixture
import io.github.libchecker.kapk.zip.patch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlin.test.*

class ApkEntryTest {
    private val path = "classes.dex"
    private val name = path.encodeToByteArray()

    @Test fun indexedAndSelectiveQueriesKeepOrderIdentityAndRawNames() = runTest {
        val bytes = ZipFixture(
            Member("assets/".encodeToByteArray(), payload = byteArrayOf()),
            Member(name, method = 8, flags = 8, wide = true),
            Member(byteArrayOf(-1)),
            zip64 = true,
        ).bytes
        for (selective in listOf(false, true)) {
            Apk.open(bytes, ApkOptions(selective = selective)).use { apk ->
                assertTrue(apk.containsEntry(path).getOrThrow())
                assertFalse(apk.containsEntry("missing").getOrThrow())
                assertNull(apk.entry("missing").getOrThrow())
                val filtered = apk.findEntries { it.name?.endsWith(".dex") == true }.getOrThrow().single()
                assertEquals("hello", apk.readEntry(filtered).getOrThrow().decodeToString())
                val entries = apk.entries().getOrThrow()
                assertSame(entries, apk.entries().getOrThrow())
                assertTrue(entries.first().isDirectory)
                val entry = assertNotNull(apk.entry(path).getOrThrow())
                assertSame(entries[1], entry)
                assertEquals(1, entry.ordinal)
                assertTrue(entry.isDeflated)
                assertEquals(8, entry.flags)
                assertEquals(0x3610a686L, entry.crc32)
                assertEquals(5L, entry.size)
                assertEquals(7L, entry.compressedSize)
                entry.rawName().fill(0)
                assertContentEquals(name, entry.rawName())
                assertTrue(apk.dataOffset(entry).getOrThrow() > entry.localHeaderOffset + 30)
                assertNull(entries.last().name)
                assertContentEquals(byteArrayOf(-1), entries.last().rawName())
                assertEquals("hello", apk.readEntry(entries.last()).getOrThrow().decodeToString())
            }
        }
    }

    @Test fun ambiguousNamesNeedAnEntryFromTheSameArchive() = runTest {
        val bytes = ZipFixture(Member(name), Member(name, payload = byteArrayOf(42))).bytes
        val apk = Apk.open(bytes)
        val entries = apk.use {
            assertEquals(IssueKind.AMBIGUOUS, it.entry(path).issues.single().kind)
            assertEquals(IssueKind.AMBIGUOUS, it.containsEntry(path).issues.single().kind)
            assertEquals(IssueKind.AMBIGUOUS, it.readEntryTo(path) { fail() }.issues.single().kind)
            assertEquals(IssueKind.MISSING, it.readEntry("missing").issues.single().kind)
            val entries = it.findEntries { entry -> entry.isStored }.getOrThrow()
            assertEquals(listOf(0, 1), entries.map { entry -> entry.ordinal })
            assertEquals("hello", it.readEntry(entries.first()).getOrThrow().decodeToString())
            it.readEntryTo(entries.last()) { chunk -> assertContentEquals(byteArrayOf(42), chunk) }.getOrThrow()
            entries
        }
        assertFailsWith<IllegalStateException> { apk.entries() }
        assertFailsWith<IllegalStateException> { apk.readEntry(entries.first()) }
        Apk.open(bytes).use {
            assertTrue(it.dataOffset(entries.first()) is ParseResult.Failure)
            assertTrue(it.readEntry(entries.first()) is ParseResult.Failure)
            assertTrue(it.readEntryTo(entries.first()) { fail() } is ParseResult.Failure)
        }
    }

    @Test fun streamingHonorsBudgetsAndChecksIntegrityAfterDelivery() = runTest {
        val payload = ByteArray(140000) { it.toByte() }
        val f = ZipFixture(Member(name, payload = payload))
        Apk.open(f.bytes, ApkOptions(maxBufferBytes = 1)).use { apk ->
            assertEquals(IssueKind.BUDGET, apk.readEntry(path).issues.single().kind)
            var total = 0
            apk.readEntryTo(path) { chunk ->
                yield()
                assertTrue(chunk.size <= 65536)
                assertContentEquals(payload.copyOfRange(total, total + chunk.size), chunk)
                total += chunk.size
                chunk.fill(0)
            }.getOrThrow()
            assertEquals(payload.size, total)
        }
        Apk.open(f.bytes.patch(f.central - 1, 0, 1)).use { apk ->
            var delivered = 0
            val result = apk.readEntryTo(path) { delivered += it.size }
            assertEquals(payload.size, delivered)
            assertEquals(IssueKind.INTEGRITY, result.issues.single().kind)
        }
        Apk.open(ZipFixture(Member(name, 8)).bytes, ApkOptions(outputBytes = 4)).use {
            assertEquals(IssueKind.BUDGET, it.readEntryTo(path) { fail() }.issues.single().kind)
        }
    }

    @Test fun callerFailuresAndCancellationEscapeUnchanged() = runTest {
        Apk.open(ZipFixture(Member(name, 8)).bytes).use { apk ->
            val error = IllegalArgumentException("consumer")
            assertSame(error, assertFailsWith<IllegalArgumentException> { apk.findEntries { throw error } })
            assertSame(error, assertFailsWith<IllegalArgumentException> { apk.readEntryTo(path) { throw error } })
            assertFailsWith<CancellationException> { apk.readEntryTo(path) { throw CancellationException() } }
            assertEquals("hello", apk.readEntry(path).getOrThrow().decodeToString())
        }
    }
}
