package io.github.libchecker.kapk

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlin.test.*

class ConvenienceTest {
    @Test fun shortcutsPreserveInputAndQuery() = runTest {
        val bytes = baseApk()
        val input = object : RandomAccessSource {
            override val size = bytes.size.toLong()
            override suspend fun readAt(offset: Long, count: Int) = bytes.copyOfRange(offset.toInt(), offset.toInt() + count)
        }
        assertEquals(Apk.identity(bytes), Apk.identity(input))
        assertEquals(Apk.inspect(bytes), Apk.inspect(input))
        assertEquals(5, Apk.manifest(input, ManifestQuery.Full).getOrThrow().components!!.size)
        Apk.tryBorrow(input).getOrThrow().close()
        assertEquals("dev.kapk.fixture", Apk.identity(input).getOrThrow().packageName)
        assertIs<ParseResult.Failure>(Apk.tryOpen(byteArrayOf()))
        assertIs<ParseResult.Failure>(Dex.tryOpen(byteArrayOf()))
        assertFailsWith<ApkException> { Dex.openOrThrow(byteArrayOf()) }
        Dex.openOrThrow(dexFixture()).use { assertEquals(1, it.header.classes) }
    }

    @Test fun transformationsKeepEvidenceAndAllDiagnostics() {
        val a = ParseIssue(IssueKind.IO, "a")
        val b = ParseIssue(IssueKind.BUDGET, "b")
        val p = ParseResult.Partial(2, listOf(a))
        assertNull(p.getOrNull())
        assertEquals(2, p.valueOrNull())
        assertEquals(-1, p.getOrElse { -1 })
        assertTrue(p.map { it + 1 }.isPartial)
        assertEquals(listOf(a, b), p.flatMap { ParseResult.Partial(it, listOf(b)) }.issues)
        assertEquals(listOf(a, b), p.flatMap { ParseResult.Failure(b) }.issues)
        assertTrue(p.flatMap { ParseResult.Complete(it) }.isPartial)
        assertTrue(ParseResult.Complete(2).map { it }.isComplete)
        assertNull(ParseResult.Complete<String?>(null).getOrElse { "unused" })
        val callbacks = mutableListOf<Int>()
        p.onPartial { value, _ -> callbacks += value }.onComplete { fail() }.onFailure { fail() }
        ParseResult.Complete(3).onComplete { callbacks += it }
        ParseResult.Failure(b).onFailure { callbacks += 4 }
        assertEquals(listOf(2, 3, 4), callbacks)
        assertFailsWith<CancellationException> { p.map { throw CancellationException() } }
    }
}
