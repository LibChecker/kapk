@file:OptIn(io.github.libchecker.kapk.spi.InternalDecoderApi::class)

package io.github.libchecker.kapk.io

import io.github.libchecker.kapk.spi.DeflateBackendV1
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.test.runTest
import kotlin.test.*

class BulkInflationTest {
    private val length = 1 shl 20

    private class Input : BufferedArchiveSource {
        var reads = 0
        var failure: Exception? = null
        override val size = 19L
        override suspend fun readAt(offset: Long, count: Int) = error("unexpected read")
        override suspend fun readInto(offset: Long, destination: ByteArray, count: Int) {
            assertEquals(3L, offset)
            assertEquals(16, count)
            reads++
            failure?.let { throw it }
            destination[0] = 42
        }
        override suspend fun inflateTo(offset: Long, count: Long, emit: suspend (ByteArray) -> Unit) =
            error("unexpected retry")
        override fun close() = Unit
    }

    @Test fun budgetsIncludeCopiesAndGuardTheOutputTail() = runTest {
        val source = Input()
        val out = ByteArray(length + 7) { 1 }
        val limit = 2 * (out.size + 16) + 65536
        val budget = ReadBudget(0, length + 1L)
        var delivered = 0
        val backend = DeflateBackendV1 { bytes, n, dst, size, cancelled ->
            assertEquals(1L, budget.outputLeft)
            assertFalse(cancelled())
            assertEquals(16, n)
            assertEquals(length, size)
            dst.fill(bytes.first(), 0, size)
            size
        }
        InflateWorkspace().use { workspace ->
            assertNull(workspace.tryInflate(source, 3, 16, out, length, limit - 1, budget, { _, _ -> fail() }) {
                fail("insufficient buffer must skip lookup")
            })
            assertNull(workspace.tryInflate(source, 3, 16, out, length, limit, budget, { _, _ -> fail() }) { null })
            assertEquals(0, source.reads)
            assertEquals(length, workspace.tryInflate(source, 3, 16, out, length, limit, budget, { start, n ->
                assertEquals(delivered, start)
                assertEquals(1L, budget.outputLeft)
                delivered += n
            }) { backend })
            assertEquals(length, delivered)
            assertEquals(42, out[length - 1].toInt())
            assertEquals(1, out[length].toInt())
            assertFalse(budget.bulk.tryLock())
        }
        assertFalse(budget.bulk.isLocked)
        assertEquals(1, source.reads)
    }

    @Test fun noDoubleReadOrRefundOfProducedBytes() = runTest {
        val source = Input()
        val out = ByteArray(length)
        val budget = ReadBudget(0, length * 3L)
        val workspace = InflateWorkspace()
        suspend fun attempt(b: DeflateBackendV1) =
            workspace.tryInflate(source, 3, 16, out, length, Int.MAX_VALUE, budget, { _, _ -> fail() }) { b }
        val bad = DeflateBackendV1 { _, _, _, _, _ -> 77.inv() }
        source.failure = CancellationException("cancel input")
        assertFailsWith<CancellationException> { attempt(bad) }
        assertEquals(length * 3L, budget.outputLeft)
        source.failure = null
        assertFailsWith<IllegalArgumentException> { attempt(bad) }
        val child = async {
            val job = currentCoroutineContext()[Job]!!
            attempt { _, _, _, _, cancelled ->
                job.cancel(CancellationException("stop in decoder"))
                assertTrue(cancelled())
                8192.inv()
            }
        }
        assertFailsWith<CancellationException> { child.await() }
        assertEquals(length * 3L - 77 - 8192, budget.outputLeft)
        assertFailsWith<IllegalArgumentException> { attempt { _, _, _, _, _ -> (length + 1).inv() } }
        assertEquals(length * 2L - 77 - 8192 - 1, budget.outputLeft)
        workspace.close()
        assertEquals(4, source.reads)
    }

    @Test fun aSuccessfulReadLeavesTheLastByteForAnotherConsumer() = runTest {
        val budget = ReadBudget(0, length + 1L)
        val out = ByteArray(length)
        InflateWorkspace().use { workspace ->
            val n = workspace.tryInflate(Input(), 3, 16, out, length, Int.MAX_VALUE, budget, { _, _ -> }) {
                DeflateBackendV1 { _, _, _, count, _ ->
                    budget.chargeOutput(1)
                    count
                }
            }
            assertEquals(length, n)
            assertEquals(0L, budget.outputLeft)
        }
    }

    @Test fun insufficientQuotaOrBusyWorkspaceFallsBackBeforeReading() = runTest {
        val source = Input()
        val out = ByteArray(length)
        val backend = DeflateBackendV1 { _, _, _, _, _ -> fail() }
        suspend fun attempt(budget: ReadBudget) = InflateWorkspace().use {
            it.tryInflate(source, 3, 16, out, length, Int.MAX_VALUE, budget, { _, _ -> fail() }) { backend }
        }
        val tight = ReadBudget(0, length.toLong())
        assertNull(attempt(tight))
        assertEquals(length.toLong(), tight.outputLeft)
        // Leave enough quota so this attempt actually reaches the lock.
        val budget = ReadBudget(0, length + 1L)
        budget.bulk.lock()
        assertNull(attempt(budget))
        assertTrue(budget.bulk.isLocked)
        budget.bulk.unlock()
        assertEquals(length + 1L, budget.outputLeft)
        assertEquals(0, source.reads)
    }

    @Test fun declinedAllocationReleasesTheLeaseAndKeepsTheQuota() = runTest {
        val source = Input()
        val budget = ReadBudget(0, length + 1L)
        val backend = object : DeflateBackendV1 {
            override fun allocateInput(size: Int): ByteArray? {
                assertTrue(budget.bulk.isLocked)
                assertEquals(16, size)
                return null
            }
            override fun inflate(
                input: ByteArray, count: Int, output: ByteArray, length: Int, cancelled: () -> Boolean,
            ): Int = fail()
        }
        InflateWorkspace().use { workspace ->
            assertNull(workspace.tryInflate(
                source, 3, 16, ByteArray(length), length, Int.MAX_VALUE, budget, { _, _ -> fail() },
            ) { backend })
            assertFalse(budget.bulk.isLocked)
        }
        assertEquals(length + 1L, budget.outputLeft)
        assertEquals(0, source.reads)
    }
}
