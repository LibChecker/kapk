package io.github.libchecker.kapk

import io.github.libchecker.kapk.zip.ZipFixture
import io.github.libchecker.kapk.zip.patch
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlin.test.*

class ElfStreamTest {
    private class Guarded(bytes: ByteArray, val chunk: Int = 4096) : ByteArrayInputStream(bytes) {
        val consumed get() = pos
        var closed = false
        var failAt = Int.MAX_VALUE
        override fun available(): Int = 0
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            assertTrue(len in 1..4096)
            if (pos >= failAt) throw IOException("read failed")
            return super.read(b, off, minOf(chunk, len))
        }
        override fun close() { closed = true }
    }

    private suspend fun directory(block: suspend (File) -> Unit) {
        val dir = File.createTempFile("kapk", ".test")
        check(dir.delete() && dir.mkdir())
        try {
            block(dir)
            assertTrue(dir.listFiles()!!.isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun prefixIsBoundedEvenOnShortReadsAndExtendedCounts() = runTest {
        val raw = elf64Fixture()
        val moved = raw.copyOf(8 shl 20).patch(32, 4083, 8).patch(40, 8000, 8)
            .patch(56, 65535, 2).patch(58, 64, 2).patch(8044, raw[56].toLong())
        raw.copyInto(moved, 4083, 64, 64 + raw[56] * 56)
        val input = Guarded(moved, 3)
        val expected = Elf.withDetails(raw) { it.layoutEvidence() }
        assertEquals(expected, Elf.layoutEvidence(input, moved.size.toLong()))
        assertEquals(8048, input.consumed)
        assertFalse(input.closed)
        val unknown = Guarded(raw)
        assertEquals(IssueKind.UNSUPPORTED, Elf.layoutEvidence(unknown, -1).issues.single().kind)
        assertEquals(0, unknown.consumed)
        val far = raw.patch(32, 4L shl 20, 8)
        assertIs<ParseResult.Failure>(Elf.layoutEvidence(Guarded(far), 8L shl 20))
        for (options in listOf(ApkOptions(maxBufferBytes = 4096), ApkOptions(inputBytes = 4096),
            ApkOptions(outputBytes = 4096))) {
            val limited = Guarded(moved)
            assertEquals(IssueKind.BUDGET, Elf.layoutEvidence(limited, moved.size.toLong(), options).issues.single().kind)
            assertTrue(limited.consumed <= 4096)
        }
    }

    @Test fun selectedRecordDeterminesContentRegardlessOfPath() = runTest {
        val first = elf32Fixture()
        val second = elf64Fixture()
        val fixture = ZipFixture(member("same.so", first), member("same.so", second, true),
            member("alias.so", first, true))
        val file = File.createTempFile("kapk", ".zip")
        try {
            file.writeBytes(fixture.bytes)
            KapkZipFile(file).use { zip ->
                zip.entries().toList().zip(listOf(first, second, first)).forEach { (entry, bytes) ->
                    val expected = Elf.withDetails(bytes) { it.layoutEvidence() }
                    assertEquals(expected, zip.getInputStream(entry).use { Elf.layoutEvidence(it, entry.size) })
                    val names = zip.getInputStream(entry).use { stream ->
                        Elf.withDetails(stream, entry.size) { it.recoverNeeded() }
                    }
                    assertEquals(Elf.needed(bytes).getOrThrow().map { it.toList() }, names.getOrThrow().map { it.toList() })
                }
            }
        } finally { file.delete() }
    }

    @Test fun spillThresholdBackwardQueriesAndLifetime() = runTest {
        directory { dir ->
            val raw = elf64Fixture()
            val expected = Elf.visitSymbols(raw) { true }.getOrThrow()
            val threshold = 1 shl 20
            for (length in listOf(threshold - 1, threshold, threshold + 1, threshold + 12345)) {
                val bytes = raw.copyOf(length)
                for (size in listOf(null, length.toLong())) {
                    val input = Guarded(bytes, 511)
                    lateinit var borrowed: ElfDetails
                    val result = Elf.withDetails(input, size, temporaryDirectory = dir) { view ->
                        borrowed = view
                        assertEquals(if (length > threshold) 1 else 0, dir.listFiles()!!.size)
                        assertEquals(expected, view.recoverSymbols { true }.getOrThrow())
                        assertEquals(2, view.needed().getOrThrow().size)
                        view.layout()
                    }
                    assertEquals(Elf.layout(raw), result)
                    assertEquals(length, input.consumed)
                    assertFalse(input.closed)
                    assertFailsWith<IllegalStateException> { borrowed.needed() }
                    assertTrue(dir.listFiles()!!.isEmpty())
                }
            }
            val extra = raw.copyOf(threshold + 1)
            val limited = Guarded(extra)
            val failed = Elf.withDetails(limited, extra.size.toLong()) { it.needed() }
            assertEquals(IssueKind.BUDGET, failed.issues.single().kind)
            assertEquals(0, limited.consumed)
        }
    }

    @Test fun lengthAndBudgetChecksPrecedeCallbacks() = runTest {
        val data = elf64Fixture()
        val n = data.size.toLong()
        directory { dir ->
            for (buffer in listOf(64, 1 shl 20)) {
                suspend fun read(size: Long?, budget: Long) = Elf.withDetails(
                    Guarded(data, 7), size, ApkOptions(maxBufferBytes = buffer, outputBytes = budget), dir,
                ) { it.layout() }
                assertEquals(Elf.layout(data), read(null, n))
                assertEquals(Elf.layout(data), read(n, n))
                for (size in listOf(null, n)) {
                    assertEquals(IssueKind.BUDGET, read(size, n - 1).issues.single().kind)
                }
                for (size in listOf(n - 1, n + 1)) {
                    assertEquals(IssueKind.MALFORMED, read(size, n + 1).issues.single().kind)
                }
            }
            assertEquals(Elf.layout(data), Elf.withDetails(Guarded(data, 0), n) { it.layout() })
            assertEquals(Elf.withDetails(data) { it.layoutEvidence() }, Elf.layoutEvidence(Guarded(data, 0), n))
            val bad = data.copyOf(63)
            assertIs<ParseResult.Failure>(Elf.layoutEvidence(Guarded(bad), n))
            assertIs<ParseResult.Failure>(Elf.withDetails(Guarded(bad), n) { it.layout() })
        }
    }

    @Test fun failuresAndCancellationLeaveNoFilesOrCachedSuccess() = runTest {
        val data = elf64Fixture().copyOf(50000)
        val options = ApkOptions(maxBufferBytes = 4096)
        directory { dir ->
            val broken = Guarded(data).apply { failAt = 12000 }
            assertEquals(IssueKind.IO, Elf.withDetails(broken, null, options, dir) { it.needed() }.issues.single().kind)
            assertTrue(dir.listFiles()!!.isEmpty())
            val stream = Guarded(data)
            assertFailsWith<CancellationException> {
                Elf.withDetails(stream, null, options, dir, {
                    if (stream.consumed >= 12000) throw CancellationException()
                }) { it.needed() }
            }
            assertTrue(stream.consumed <= 16096)
            assertFalse(stream.closed)
            assertTrue(dir.listFiles()!!.isEmpty())
            val failure = IllegalArgumentException("caller")
            assertSame(failure, assertFails {
                Elf.withDetails<Unit>(Guarded(data), null, options, dir) { throw failure }
            })
            assertTrue(dir.listFiles()!!.isEmpty())
            val retry = Elf.withDetails(Guarded(data), null, options, dir) { view ->
                assertIs<ParseResult.Failure>(view.visitSymbols(ElfSymbolLimits(0)) { true })
                view.visitSymbols { true }
            }
            assertEquals(Elf.visitSymbols(data) { true }, retry)
        }
    }

    @Test fun externalCancellationInterruptsReadsAndTableWalks() = runTest {
        val far = Guarded(elf64Fixture().copyOf(50000).patch(32, 40000, 8))
        assertFailsWith<CancellationException> {
            Elf.layoutEvidence(far, 50000) { if (far.consumed >= 12288) throw CancellationException() }
        }
        assertTrue(far.consumed <= 16384)
        val raw = elf64Fixture()
        val many = raw.copyOf(56064).patch(56, 1000, 2)
        val file = File.createTempFile("kapk", ".so")
        try {
            for (bytes in listOf(many, raw)) {
                file.writeBytes(bytes)
                for (memory in listOf(true, false)) {
                    var checks = 0
                    val poll = { if (++checks == 14) throw CancellationException() }
                    val query: suspend (ElfDetails) -> ParseResult<*> =
                        { if (bytes === many) it.layoutEvidence() else it.needed() }
                    assertFailsWith<CancellationException> {
                        if (memory) Elf.withDetails(bytes, poll, query) else Elf.withDetails(file, checkCancelled = poll, block = query)
                    }
                    assertEquals(14, checks)
                }
            }
        } finally { file.delete() }
    }
}
