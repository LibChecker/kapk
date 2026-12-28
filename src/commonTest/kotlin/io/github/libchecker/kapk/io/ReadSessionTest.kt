package io.github.libchecker.kapk.io

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ReadSessionTest {
    private val data = ByteArray(31) { it.toByte() }

    @Test
    fun readsAcrossPagesAndClipsTheLastPage() = runTest {
        withFixture(data) { source ->
            val budget = ReadBudget(31, 0)
            ReadSession(source, budget, pageSize = 8).use { session ->
                val root = session.root
                assertContentEquals(data.copyOfRange(7, 31), root.window(7, 24).readBytes(24))
                assertEquals(0L, budget.inputLeft)
                assertEquals(0, root.window(31, 0).remaining)
                assertEquals(0x08070605L, root.window(5, 4).readU32Le())
                assertFailsWith<IllegalArgumentException> { root.window(31, 1) }
            }
        }
    }

    @Test
    fun limitsPrefetchAndReusesParentPagesInChildSlices() = runTest {
        withFixture(data) { source ->
            val budget = ReadBudget(3, 0)
            ReadSession(source, budget, pageSize = 8).use { session ->
                assertContentEquals(byteArrayOf(7, 8, 9), session.root.window(7, 3).readBytes(3))
                assertEquals(0L, budget.inputLeft)
                val child = session.root.slice(7, 3)
                assertEquals(0x0908, child.window(1, 2).readU16Le())
                assertFailsWith<BudgetExceeded> { session.root.window(6, 1) }
            }
        }
    }

    @Test
    fun siblingsShareQuotaAndNestedReadsStayInsideSlice() = runTest {
        withFixture(data) { source ->
            val budget = ReadBudget(5, 0, maxWindowBytes = 4, maxDepth = 2)
            ReadSession(source, budget).use { session ->
                val parent = session.root.slice(3, 15)
                val child = parent.slice(2, 5)
                assertEquals(5L, child.size)
                assertFailsWith<IllegalArgumentException> { child.window(-1, 1) }
                assertFailsWith<IllegalArgumentException> { child.slice(Long.MAX_VALUE, 1) }
                assertFailsWith<IllegalArgumentException> { child.inflateTo(1, 5) {} }
                assertEquals(Limit.DEPTH, assertFailsWith<BudgetExceeded> { child.slice(0, 0) }.limit)
                assertEquals(Limit.WINDOW, assertFailsWith<BudgetExceeded> { child.window(0, 5) }.limit)
                assertEquals(5L, budget.inputLeft)
                assertEquals(5, child.window(0, 1).readU8())
                assertEquals(0x0908, child.window(3, 2).readU16Le())
                assertEquals(0L, budget.inputLeft)
                val other = parent.slice(8, 1)
                assertEquals(Limit.INPUT, assertFailsWith<BudgetExceeded> { other.window(0, 1) }.limit)
            }
        }
    }

    @Test
    fun evictsLeastRecentlyUsedPageAndKeepsExistingCursorsValid() = runTest {
        withFixture(data) { source ->
            val budget = ReadBudget(12, 0)
            ReadSession(source, budget, pageSize = 4, maxPages = 2).use { session ->
                val root = session.root
                root.window(0, 1)
                val retained = root.window(4, 1)
                root.window(0, 1).readBytes(1)[0] = 99
                root.window(8, 1)
                assertEquals(0, root.window(0, 1).readU8())
                assertFailsWith<BudgetExceeded> { root.window(4, 1) }
                assertEquals(4, retained.readU8())
            }
        }
    }

    @Test
    fun concurrentReadersOnlyPayOnceForTheSamePage() = runTest {
        withFixture(data) { source ->
            ReadSession(source, ReadBudget(8, 0), pageSize = 8).use { session ->
                val reads = List(8) { async { session.root.window(it.toLong(), 1).readU8() } }
                assertEquals((0..7).toList(), reads.awaitAll())
                assertEquals(0L, session.budget.inputLeft)
            }
        }
    }

    @Test
    fun chargesActualInflatedBytesAcrossSlicesBeforeDelivery() = runTest {
        // A single stored DEFLATE block containing three bytes.
        val stream = byteArrayOf(1, 3, 0, -4, -1, 1, 2, 3)
        withFixture(stream + stream) { source ->
            val budget = ReadBudget(16, 5)
            ReadSession(source, budget).use { session ->
                val first = session.root.slice(0, 8)
                val second = session.root.slice(8, 8)
                val output = mutableListOf<Byte>()
                first.inflateTo(0, 8) { output.addAll(it.toList()) }
                assertContentEquals(byteArrayOf(1, 2, 3), output.toByteArray())
                assertEquals(2L, budget.outputLeft)
                val failure = assertFailsWith<BudgetExceeded> {
                    second.inflateTo(0, 8) { output.addAll(it.toList()) }
                }
                assertEquals(Limit.OUTPUT, failure.limit)
                assertTrue(output.size <= 5)
                assertEquals(0L, budget.outputLeft)
                assertEquals(0L, budget.inputLeft)
                assertEquals(Limit.INPUT, assertFailsWith<BudgetExceeded> { first.inflateTo(0, 8) {} }.limit)
            }
        }
    }

    @Test
    fun cancellationStopsStreamingAndDoesNotCloseBorrowedSource() = runTest {
        val block = ByteArray(32768)
        val stream = byteArrayOf(1, 0, -128, -1, 127) + block
        withFixture(stream) { source ->
            val budget = ReadBudget(stream.size.toLong(), block.size.toLong())
            val session = ReadSession(source, budget)
            val child = session.root.slice(0, source.size)
            var delivered = 0
            val operation = async {
                child.inflateTo(0, child.size) {
                    delivered += it.size
                    currentCoroutineContext().cancel()
                }
            }
            assertFailsWith<CancellationException> { operation.await() }
            assertTrue(delivered in 1 until block.size)
            assertEquals(block.size.toLong() - delivered, budget.outputLeft)
            session.close()
            session.close()
            assertFailsWith<IllegalStateException> { child.window(0, 0) }
            assertContentEquals(byteArrayOf(1), source.readAt(0, 1))
        }
    }

    @Test
    fun usesLongOffsetsWithoutWrappingAtEndOfSource() = runTest {
        val source = object : ArchiveSource {
            override val size = Long.MAX_VALUE
            override suspend fun readAt(offset: Long, count: Int): ByteArray {
                assertEquals(Long.MAX_VALUE - 3, offset)
                assertEquals(3, count)
                return byteArrayOf(1, 2, 3)
            }
            override suspend fun inflateTo(offset: Long, count: Long, emit: suspend (ByteArray) -> Unit) =
                error("Unexpected inflation")
            override fun close() = Unit
        }
        ReadSession(source, ReadBudget(3, 0)).use { session ->
            val tail = session.root.slice(Long.MAX_VALUE - 3, 3)
            assertEquals(3, tail.window(2, 1).readU8())
            assertFailsWith<IllegalArgumentException> { session.root.slice(Long.MAX_VALUE, 1) }
            assertFailsWith<IllegalArgumentException> { tail.window(Long.MAX_VALUE, 1) }
        }
    }
}
