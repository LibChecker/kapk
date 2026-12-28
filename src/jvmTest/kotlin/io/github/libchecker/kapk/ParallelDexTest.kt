package io.github.libchecker.kapk

import io.github.libchecker.kapk.binary.fixtureEntry
import io.github.libchecker.kapk.io.BufferedArchiveSource
import io.github.libchecker.kapk.io.INFLATE_BLOCK
import io.github.libchecker.kapk.io.inflateBytes
import io.github.libchecker.kapk.zip.ZipFixture
import io.github.libchecker.kapk.zip.patch
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlin.test.*

private class ObservedSource(
    private val bytes: ByteArray,
    private val onInflate: suspend (Int) -> Unit = {},
) : BufferedArchiveSource {
    override val size = bytes.size.toLong()
    val reads = AtomicInteger()
    val active = AtomicInteger()
    val peak = AtomicInteger()

    override suspend fun readAt(offset: Long, count: Int) = bytes.copyOfRange(offset.toInt(), offset.toInt() + count)

    override suspend fun readInto(offset: Long, destination: ByteArray, count: Int) {
        val now = active.incrementAndGet()
        try {
            peak.updateAndGet { maxOf(it, now) }
            onInflate(reads.incrementAndGet())
            bytes.copyInto(destination, 0, offset.toInt(), offset.toInt() + count)
        } finally {
            active.decrementAndGet()
        }
    }

    override suspend fun inflateTo(offset: Long, count: Long, emit: suspend (ByteArray) -> Unit) =
        inflateBytes(bytes, offset.toInt(), count.toInt(), emit)

    override fun close() = Unit
}

class ParallelDexTest {
    private val query = dexScanQuery {
        group("call") { string("marker"); calls("dev.kapk.fixture.Calls", "used") }
        stringPrefix("~~R8")
        annotations("kotlin.Metadata") { elements("mv") }
    }

    private val input = ZipFixture(
        member("classes.dex", annotatedDex(), true),
        member("classes3.dex", dexFixture(), true),
        member("classes2.dex", annotatedDex(), true),
        member("classes4.dex", dexFixture(), true),
    ).bytes

    @Test fun overlapsTwoInflationsButConsumesInDirectoryOrder() = runBlocking<Unit> {
        val both = CompletableDeferred<Unit>()
        val source = ObservedSource(input) { n ->
            if (n == 1) both.await()
            if (n == 2) both.complete(Unit)
        }
        val expected = Apk.open(input).use { it.scanDex(query).getOrThrow() }
        val result = withTimeout(10000) {
            Apk.openOwned(source, ApkOptions()).use { it.scanDexParallel(query).getOrThrow() }
        }
        assertEquals(expected, result)
        assertEquals(2, source.peak.get())
        assertEquals(0, source.active.get())
        assertEquals(4, source.reads.get())
        assertEquals(listOf("classes.dex", "classes3.dex", "classes2.dex", "classes4.dex"),
            result.files.map { it.file.path })
        assertEquals(1, result.files.count { "call" in it.result.matches })
    }

    @Test fun earlyExitNeverStartsASecondReadAndSmallCapsFallBack() = runBlocking<Unit> {
        val source = ObservedSource(input)
        Apk.openOwned(source, ApkOptions()).use { apk ->
            val early = apk.scanDexParallel { group("hit") { className("dev.kapk.fixture.Calls") } }.getOrThrow()
            assertEquals(DexFilesVisited(1, 1, true), early.visited)
            assertEquals(1, source.reads.get())
            val expected = apk.scanDex(query)
            val entries = apk.dexEntries(DexEntryScope.ROOT)
            val capacity = entries.maxOf { it.size.toInt() }
            val cap = 2 * (capacity + INFLATE_BLOCK + 1)
            assertTrue(apk.canPrefetch(entries, capacity, cap))
            assertFalse(apk.canPrefetch(entries, capacity, cap - 1))
            assertEquals(expected, apk.scanDexParallel(query, maxParallelBufferBytes = 0))
            assertEquals(1, source.peak.get())
            assertFailsWith<IllegalArgumentException> { apk.scanDexParallel(query, maxParallelBufferBytes = -1) }
        }
    }

    @Test fun tightBudgetsCustomSourcesAndStoredEntriesUseSerialSemantics() = runBlocking<Unit> {
        for (settings in listOf(
            ApkOptions(outputBytes = annotatedDex().size.toLong()),
            ApkOptions(inputBytes = input.size + 2000L),
            ApkOptions(maxBufferBytes = annotatedDex().size),
        )) {
            val source = ObservedSource(input)
            val baseline = Apk.open(input, settings).use { it.scanDex(query) }
            Apk.openOwned(source, settings).use { apk ->
                assertEquals(baseline, apk.scanDexParallel(query))
                assertTrue(source.peak.get() <= 1)
            }
        }
        val custom = object : RandomAccessSource {
            override val size = input.size.toLong()
            override suspend fun readAt(offset: Long, count: Int) = input.copyOfRange(offset.toInt(), offset.toInt() + count)
        }
        Apk.borrow(custom).use { apk ->
            assertFalse(apk.canPrefetch(apk.dexEntries(DexEntryScope.ROOT), annotatedDex().size, Int.MAX_VALUE))
            assertEquals(apk.scanDex(query), apk.scanDexParallel(query))
        }
        val bytes = ZipFixture(member("classes.dex", annotatedDex()), member("classes2.dex", dexFixture(), true)).bytes
        Apk.open(bytes).use { apk ->
            assertFalse(apk.canPrefetch(apk.dexEntries(DexEntryScope.ROOT), annotatedDex().size, Int.MAX_VALUE))
            assertEquals(apk.scanDex(query), apk.scanDexParallel(query))
        }
    }

    @Test fun retainsLaterHitsAfterCorruptionAndKeepsIssueOrder() = runBlocking<Unit> {
        val first = member("classes.dex", annotatedDex(), true)
        val zip = ZipFixture(first, member("classes2.dex", byteArrayOf(0, 2), true),
            member("classes3.dex", annotatedDex(), true))
        val pos = first.local().size - 1
        val bad = zip.bytes.patch(pos, (zip.bytes[pos].toInt() xor 1).toLong(), 1)
        Apk.open(bad).use { apk ->
            val expected = apk.scanDex(query)
            val result = apk.scanDexParallel(query)
            assertEquals(expected, result)
            assertEquals(listOf(IssueKind.INTEGRITY, IssueKind.MALFORMED), result.issues.map { it.kind })
            assertEquals("classes3.dex", result.valueOrNull()!!.files.single().file.path)
        }
    }

    @Test fun cancellationJoinsBothWorkersBeforeReturning() = runBlocking<Unit> {
        val started = CompletableDeferred<Unit>()
        val source = ObservedSource(input) { n ->
            if (n == 2) started.complete(Unit)
            awaitCancellation()
        }
        Apk.openOwned(source, ApkOptions()).use { apk ->
            withTimeout(10000) {
                val job = async { apk.scanDexParallel(query) }
                started.await()
                job.cancelAndJoin()
                assertTrue(job.isCancelled)
            }
            assertEquals(0, source.active.get())
            assertEquals(2, source.reads.get())
            assertEquals(4, apk.entries().getOrThrow().size)
        }
    }

    @Test fun fileScansAndSplitScansKeepLogicalDexAndSplitIdentity() = runBlocking<Unit> {
        fun header(offset: Long) = ByteArray(120).also {
            "dex\n041\u0000".encodeToByteArray().copyInto(it)
        }.patch(32, 120).patch(36, 120).patch(40, 0x12345678).patch(112, 240).patch(116, offset)
        val xml = fixtureEntry("AndroidManifest.xml", canadaApk())
        val splitBytes = ZipFixture(
            member("AndroidManifest.xml", xml), member("classes.dex", header(0) + header(120), true),
            member("classes2.dex", annotatedDex(), true),
        ).bytes
        val file = File.createTempFile("kapk-dex-", ".apk")
        try {
            file.writeBytes(splitBytes)
            Apk.open(file).use { split ->
                val expected = split.scanDex(query)
                repeat(3) { assertEquals(expected, split.scanDexParallel(query)) }
                Apk.open(baseApk()).use { base ->
                    val set = ApkSet.borrow(base, listOf(split)).getOrThrow()
                    assertEquals(set.scanDex(query), set.scanDexParallel(query))
                    val result = set.scanDexParallel { stringPrefix("~~R8") }.getOrThrow()
                    assertEquals(listOf(0L, 120L, 0L), result.files.map { it.file.header.headerOffset })
                    assertTrue(result.files.all { it.file.splitName == "config.fr_rCA" })
                }
            }
        } finally {
            file.delete()
        }
    }
}
