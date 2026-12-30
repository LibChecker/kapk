package io.github.libchecker.kapk.io

import io.github.libchecker.kapk.*
import io.github.libchecker.kapk.binary.fixtureEntry
import io.github.libchecker.kapk.zip.Member
import io.github.libchecker.kapk.zip.ZipFixture
import io.github.libchecker.kapk.zip.patch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlin.test.*

private class CountingRanges(val bytes: ByteArray) : RangeSource {
    override val size = bytes.size.toLong()
    val batches = mutableListOf<List<ReadRange>>()
    var stop = false
    var probes = 0

    override suspend fun readAt(offset: Long, count: Int) = bytes.copyOfRange(offset.toInt(), offset.toInt() + count)

    override suspend fun readRanges(ranges: List<ReadRange>): ByteArray {
        batches += ranges
        if (stop) throw CancellationException()
        val data = ByteArray(ranges.sumOf { it.count })
        var cursor = 0
        for (range in ranges) {
            val offset = range.offset.toInt()
            bytes.copyInto(data, cursor, offset, offset + range.count)
            cursor += range.count
        }
        return data
    }

    override suspend fun inflatePrefix(offset: Long, count: Long, emit: suspend (ByteArray) -> Unit) {
        probes++
        inflateTo(offset, count, emit)
    }

    override suspend fun inflateTo(offset: Long, count: Long, emit: suspend (ByteArray) -> Unit) =
        inflateBytes(bytes, offset.toInt(), count.toInt(), emit)

    override fun close() = Unit
}

class RangeBatchTest {
    @Test fun offsetBatchesPreserveCallerOrderAndValidateOwnershipBeforeReading() = runTest {
        val members = List(70) { member("lib/x86/lib$it.so", byteArrayOf(5)) }
        val zip = ZipFixture(*members.toTypedArray()).bytes
        val foreign = Apk.open(zip).use { it.entries().getOrThrow().first() }
        val source = CountingRanges(zip)
        Apk.openOwned(source, ApkOptions()).use { apk ->
            val selected = apk.nativeLibraryEntries().getOrThrow().reversed()
            assertTrue(apk.dataOffsets(selected + foreign) is ParseResult.Failure)
            assertTrue(source.batches.isEmpty())
            val offsets = apk.dataOffsets(selected).getOrThrow()
            assertEquals(listOf(64, 6), source.batches.map { it.size })
            assertEquals(selected.map { apk.dataOffset(it).getOrThrow() }, offsets.values.toList())
            source.stop = true
            assertFailsWith<CancellationException> { apk.dataOffsets(selected) }
        }
    }

    @Test fun slicesChargeExactlyOnceAndCancellationKeepsTheReservation() = runTest {
        val source = CountingRanges(ByteArray(40) { it.toByte() })
        val budget = ReadBudget(12, 0)
        ReadSession(source, budget).use { session ->
            val ranges = listOf(ReadRange(7, 2), ReadRange(0, 4))
            val input = session.root.slice(5, 9)
            assertNull(input.batch(ranges, 7))
            assertEquals(12L, budget.inputLeft)
            assertTrue(source.batches.isEmpty())
            val result = assertNotNull(input.batch(ranges, 6))
            assertContentEquals(byteArrayOf(12, 13, 5, 6, 7, 8), result.readBytes(6))
            assertEquals(6L, budget.inputLeft)
            assertFailsWith<IllegalArgumentException> { input.batch(listOf(ReadRange(8, 2)), 0) }
            source.stop = true
            assertFailsWith<CancellationException> { input.batch(ranges, 0) }
            assertEquals(0L, budget.inputLeft)
        }
    }

    @Test fun batchesPreserveOrdinalsDuplicatesZip64AndLocalHeaderValidation() = runTest {
        val names = List(134) { "lib/x86/lib$it.so" }
        val members = names.mapIndexed { i, name ->
            Member(name.encodeToByteArray(), wide = i % 3 == 0, flags = if (i % 2 == 0) 8 else 0)
        }
        val f = ZipFixture(*members.toTypedArray(), members.first(), zip64 = true)
        val damaged = f.bytes.patch(members.first().local().size, 0)
        for (data in listOf(f.bytes, damaged)) {
            val expected = Apk.open(data).use { it.nativeLibraries() }
            val source = CountingRanges(data)
            val actual = Apk.openOwned(source, ApkOptions()).use { it.nativeLibraries() }
            assertEquals(expected, actual)
            assertEquals(listOf(64, 64, 7), source.batches.map { it.size })
            if (data === damaged) assertTrue(actual.isPartial)
        }
    }

    @Test fun enforcesBothBatchAndPerQueryBufferLimits() = runTest {
        val members = List(8) { member("lib/x86/" + "a".repeat(40000) + "$it.so", byteArrayOf(0)) }
        val zip = ZipFixture(*members.toTypedArray()).bytes
        for (limit in listOf(0, 82000, 1000000)) {
            val source = CountingRanges(zip)
            val libraries = Apk.openOwned(source, ApkOptions(maxBufferBytes = limit)).use { it.nativeLibraries() }
            assertEquals(8, libraries.getOrThrow().size)
            assertEquals(when (limit) { 0 -> 0; 82000 -> 4; else -> 2 }, source.batches.size)
            assertTrue(source.batches.all { fields -> fields.sumOf { it.count } <= minOf(limit, 256 * 1024) })
        }
    }

    @Test fun onlyDexHeaderProbesSelectSmallInflationBlocks() = runTest {
        val bytes = ZipFixture(
            member("classes.dex", annotatedDex(), true),
            member("classes2.dex", dexFixture(), true),
            member("classes3.dex", dexFixture()),
            member("AndroidManifest.xml", fixtureEntry("AndroidManifest.xml"), true),
            member("resources.arsc", fixtureEntry("resources.arsc")),
        ).bytes
        val expected = Apk.overview(bytes).getOrThrow()
        val source = CountingRanges(bytes)
        Apk.openOwned(source, ApkOptions()).use { apk ->
            assertEquals(expected, apk.overview().getOrThrow())
            assertEquals(2, source.probes)
            assertEquals(3, source.batches.single().size)
            assertContentEquals(annotatedDex(), apk.readEntry("classes.dex").getOrThrow())
            assertEquals(2, source.probes)
            source.stop = true
            assertFailsWith<CancellationException> { apk.dexFiles() }
        }
    }

    @Test fun tightInputBudgetUsesSerialReadsWithoutExtraCharges() = runTest {
        val f = ZipFixture(member("classes.dex", dexFixture(), true), member("classes2.dex", dexFixture(), true))
        val source = CountingRanges(f.bytes)
        val options = ApkOptions(inputBytes = f.bytes.size * 2L)
        val expected = Apk.open(f.bytes, options).use { it.dexFiles() }
        val actual = Apk.openOwned(source, options).use { it.dexFiles() }
        assertEquals(expected, actual)
        assertTrue(source.batches.isEmpty())
    }
}
