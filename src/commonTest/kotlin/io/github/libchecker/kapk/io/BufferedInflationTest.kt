package io.github.libchecker.kapk.io

import io.github.libchecker.kapk.zip.Crc32
import io.github.libchecker.kapk.zip.crc32
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlin.test.*

class BufferedInflationTest {
    private val block = ByteArray(65535) { (it * 31).toByte() }
    private val stream = byteArrayOf(0, -1, -1, 0, 0) + block + byteArrayOf(1, -1, -1, 0, 0) + block

    @Test fun crcMatchesAtEveryBlockBoundaryAndUnalignedOffset() {
        val data = ByteArray(1031) { (it * 37 + it / 3).toByte() }
        for (start in 0..7) {
            val expected = Crc32().apply { update(data, start, 1024) }.value
            for (step in 1..17) {
                val actual = crc32()
                for (i in 0 until 1024 step step) actual.update(data, start + i, minOf(step, 1024 - i))
                actual.update(data, data.size, 0)
                assertEquals(expected, actual.value)
            }
        }
    }

    @Test fun checksumSegmentsMatchThePortableReader() {
        val input = "0123456789-".encodeToByteArray()
        val checksum = crc32()
        assertEquals(0L, checksum.value)
        checksum.update(input, 1, 4)
        checksum.update(input, 5, 5)
        assertEquals(0xcbf43926L, checksum.value)
        checksum.update(block, 0, block.size)
        val expected = Crc32().apply {
            update("123456789".encodeToByteArray())
            update(block)
        }
        assertEquals(expected.value, checksum.value)
    }

    @Test fun fillsOnlyTheRequestedRangeAcrossInputAndOutputBlocks() = runTest {
        val size = block.size * 2
        withFixture(byteArrayOf(1) + stream + byteArrayOf(2)) { source ->
            val budget = ReadBudget(stream.size.toLong(), size.toLong())
            ReadSession(source, budget).use { session ->
                val output = ByteArray(size + 16) { 7 }
                val part = session.root.slice(1, stream.size.toLong())
                var next = 0
                val written = part.inflateInto(0, part.size, output, size) { at, n ->
                    assertEquals(next, at)
                    next += n
                    assertEquals((size - next).toLong(), budget.outputLeft)
                }
                assertEquals(size, written)
                assertEquals(size, next)
                assertEquals(0L, budget.inputLeft)
                assertContentEquals(block + block, output.copyOf(size))
                assertContentEquals(ByteArray(16) { 7 }, output.copyOfRange(size, output.size))
            }
        }
    }

    @Test fun noOutputAndTruncationHaveDifferentOutcomes() = runTest {
        withFixture(byteArrayOf(3, 0)) { source ->
            ReadSession(source, ReadBudget(3, 0)).use {
                assertEquals(0, it.root.inflateInto(0, 2, byteArrayOf(), 0) { _, n -> assertEquals(0, n) })
                assertFails { it.root.inflateInto(0, 1, byteArrayOf(), 0) { _, _ -> } }
            }
        }
        withFixture(stream) { source ->
            ReadSession(source, ReadBudget(source.size, 200000)).use {
                assertFails { it.root.inflateInto(0, source.size - 1, ByteArray(140000), 140000) { _, _ -> } }
            }
        }
    }

    @Test fun rejectedAndCancelledReadsKeepTheirChargesAndNeverWritePastTheLimit() = runTest {
        withFixture(stream) { source ->
            val out = ByteArray(140000) { 42 }
            val budget = ReadBudget(source.size * 3, 500000)
            ReadSession(source, budget).use {
                assertFailsWith<IllegalArgumentException> {
                    it.root.inflateInto(0, source.size, out, 7) { _, _ -> }
                }
                assertTrue(out.drop(7).all { b -> b == 42.toByte() })
                val before = budget.outputLeft
                assertFailsWith<CancellationException> {
                    it.root.inflateInto(0, source.size, out, out.size) { _, _ -> throw CancellationException() }
                }
                assertTrue(budget.outputLeft < before)
                assertEquals(source.size, budget.inputLeft)
                assertEquals(131070, it.root.inflateInto(0, source.size, out, out.size) { _, _ -> })
                assertEquals(Limit.INPUT, assertFailsWith<BudgetExceeded> {
                    it.root.inflateInto(0, source.size, out, out.size) { _, _ -> fail() }
                }.limit)
            }
            ReadSession(source, ReadBudget(source.size, 1)).use {
                assertEquals(Limit.OUTPUT, assertFailsWith<BudgetExceeded> {
                    it.root.inflateInto(0, source.size, out, out.size) { _, _ -> fail() }
                }.limit)
            }
        }
    }
}
