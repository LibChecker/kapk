package io.github.libchecker.kapk.io

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith

internal expect suspend fun withFixture(bytes: ByteArray, test: suspend (ArchiveSource) -> Unit)

private suspend fun ArchiveSource.inflate(offset: Long, count: Int, maxOutput: Int): ByteArray {
    val result = ByteArray(maxOutput)
    var written = 0
    ReadSession(this, ReadBudget(size, maxOutput.toLong())).use { session ->
        session.root.inflateTo(offset, count.toLong()) { chunk ->
            chunk.copyInto(result, written)
            written += chunk.size
        }
    }
    return result.copyOf(written)
}

class ArchiveSourceTest {
    private val prefix = byteArrayOf(0, -1, 42)
    private val suffix = byteArrayOf(-128, 17)
    private val plain = "kapk".repeat(32768).encodeToByteArray()

    // Raw zlib DEFLATE of the 128 KiB payload (wbits = -15).
    private val compressed = ("edc3b10d000008c0a05b9dbbf8ffa4874042b3a5" +
        "aa".repeat(126) + "fa0f").hexToByteArray()
    private val bytes = prefix + compressed + suffix

    @Test
    fun readsOutOfOrderAndChecksBounds() = runTest {
        withFixture(bytes) { source ->
            assertEquals(bytes.size.toLong(), source.size)
            assertContentEquals(suffix, source.readAt(source.size - suffix.size, suffix.size))
            assertContentEquals(prefix, source.readAt(0, prefix.size))
            assertContentEquals(compressed, source.readAt(prefix.size.toLong(), compressed.size))
            assertContentEquals(byteArrayOf(), source.readAt(source.size, 0))
            assertFailsWith<IllegalArgumentException> { source.readAt(-1, 1) }
            assertFailsWith<IllegalArgumentException> { source.readAt(0, -1) }
            assertFailsWith<IllegalArgumentException> { source.readAt(Long.MAX_VALUE, 2) }
            assertFailsWith<IllegalArgumentException> { source.readAt(source.size, 1) }
        }
    }

    @Test
    fun inflatesOnlyRequestedRangeAndLimitsOutput() = runTest {
        withFixture(bytes) { source ->
            val offset = prefix.size.toLong()
            assertFailsWith<BudgetExceeded> {
                source.inflate(offset, compressed.size, plain.size - 1)
            }
            assertContentEquals(plain, source.inflate(offset, compressed.size, plain.size))
            assertFails { source.inflate(offset, compressed.size - 1, plain.size) }
        }
    }

    @Test
    fun readsAcrossWindowsAndInflatesMultipleBlocks() = runTest {
        // Each raw DEFLATE stored block carries LEN and its one's complement.
        val block = ByteArray(65535) { it.toByte() }
        val stream = byteArrayOf(0, -1, -1, 0, 0) + block +
            byteArrayOf(1, -1, -1, 0, 0) + block
        withFixture(prefix + stream + suffix) { source ->
            val start = prefix.size.toLong()
            assertContentEquals(stream, source.readAt(start, stream.size))
            assertContentEquals(block + block, source.inflate(start, stream.size, block.size * 2))
        }
    }

    @Test
    fun acceptsEmptyStreamWithZeroBudget() = runTest {
        withFixture(byteArrayOf(3, 0)) { source ->
            assertContentEquals(byteArrayOf(), source.inflate(0, 2, 0))
        }
    }

    @Test
    fun closeIsIdempotentAndRejectsFurtherReads() = runTest {
        withFixture(bytes) { source ->
            source.close()
            assertFailsWith<IllegalStateException> { source.readAt(0, 0) }
            source.close()
            assertFailsWith<IllegalStateException> { source.readAt(0, 1) }
            assertFailsWith<IllegalStateException> { source.inflate(0, 1, 1) }
        }
    }
}
