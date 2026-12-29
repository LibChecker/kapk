@file:OptIn(io.github.libchecker.kapk.spi.InternalDecoderApi::class)

package io.github.libchecker.kapk.io

import io.github.libchecker.kapk.spi.DeflateBackendV1
import io.github.libchecker.kapk.spi.platformDecoder
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal const val MAX_PACKED = 8 * 1024 * 1024
private const val MIN_PLAIN = 1024 * 1024
private const val MAX_PLAIN = 32 * MIN_PLAIN
private const val BLOCK = 64 * 1024

/** Private to a traversal, or to one complete read. Never wait for another query's input array. */
internal class InflateWorkspace(private val capacity: Int = 0) : AutoCloseable {
    private var lease: Mutex? = null
    private var input: ByteArray? = null

    override fun close() {
        input = null
        lease?.unlock()
        lease = null
    }

    /** A null result always precedes input I/O. The caller already reserved the compressed range. */
    suspend fun tryInflate(
        source: BufferedArchiveSource, offset: Long, count: Long,
        output: ByteArray, length: Int, limit: Int, budget: ReadBudget,
        consume: (Int, Int) -> Unit,
        discover: () -> DeflateBackendV1? = ::platformDecoder,
    ): Int? {
        if (length !in MIN_PLAIN..MAX_PLAIN || count !in 1..MAX_PACKED.toLong()) return null
        val size = maxOf(count.toInt(), capacity, input?.size ?: 0)
        // Charge worst-case JNI copies, including the unused tail of a reused array.
        if (size > MAX_PACKED || 2L * (size.toLong() + output.size) + BLOCK > limit) return null
        val backend = discover() ?: return null
        if (lease == null) {
            if (!budget.bulk.tryLock()) return null
            lease = budget.bulk
        }
        if ((input?.size ?: 0) < size) {
            input = null
            input = backend.allocateInput(size)
            if (input == null) {
                close()
                return null
            }
        }
        val reserved = length + 1
        if (!budget.lock.withLock { budget.reserveOutput(reserved) }) return null
        val context = currentCoroutineContext()
        var charged = 0
        val result: Int
        try {
            val packed = checkNotNull(input)
            source.readInto(offset, packed, count.toInt())
            context.ensureActive()
            // A backend that unexpectedly throws after starting cannot prove a smaller charge.
            charged = reserved
            result = backend.inflate(packed, count.toInt(), output, length) { !context.isActive }
            val produced = if (result < 0) result.inv() else result
            require(produced <= reserved) { "Invalid decoder progress" }
            charged = produced
        } finally {
            // Never hold the session mutex across I/O, native work, or a callback.
            if (charged < reserved) withContext(NonCancellable) {
                budget.lock.withLock { budget.releaseOutput(reserved - charged) }
            }
        }
        context.ensureActive()
        require(result in 0..length) { "Invalid or oversized DEFLATE stream" }
        var start = 0
        while (start < result) {
            context.ensureActive()
            val n = minOf(BLOCK, result - start)
            consume(start, n)
            start += n
        }
        return result
    }
}
