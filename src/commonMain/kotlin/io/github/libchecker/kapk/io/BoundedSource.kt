package io.github.libchecker.kapk.io

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.withLock

internal class PageWindow(val offset: Long, val reader: BinaryReader)

internal interface BoundedSource {
    val maxWindowBytes: Int
    val size: Long
    fun blockInflater(): BlockInflater?
    val supportsRanges: Boolean
    suspend fun batch(ranges: List<ReadRange>, headroom: Long): BinaryReader?
    fun bytesInPage(offset: Long): Int
    fun slice(offset: Long, length: Long): BoundedSource
    suspend fun tryReadFully(buffer: () -> ByteArray): ByteArray?
    suspend fun pageWindow(offset: Long, count: Int): PageWindow
    suspend fun window(offset: Long, count: Int): BinaryReader
    suspend fun inflateTo(offset: Long, count: Long, prefix: Boolean = false, emit: suspend (ByteArray) -> Unit)
    suspend fun inflateInto(
        offset: Long, count: Long, bytes: ByteArray, length: Int,
        workspace: InflateWorkspace? = null, consume: (Int, Int) -> Unit,
    ): Int
}

/** Borrows the archive. Close after all queries finish, before closing the archive. */
internal class ReadSession(
    private val source: ArchiveSource,
    val budget: ReadBudget,
    private val pageSize: Int = minOf(64 * 1024, budget.maxWindowBytes),
    private val maxPages: Int = 8,
    private val bulkLimit: Int = 0,
) : AutoCloseable {
    init {
        require(source.size >= 0 && pageSize in 1..budget.maxWindowBytes && maxPages > 0)
    }

    private val lock = budget.lock

    private class Page(val start: Long, val bytes: ByteArray) {
        val end = start + bytes.size
    }

    private val pages = linkedMapOf<Long, Page>()
    private var closed = false
    val root: BoundedSource = Slice(0, source.size, 0)

    /** Reserve once before a blocking reader starts pulling compressed input. */
    internal suspend fun reserveStream(offset: Long, count: Long): BufferedArchiveSource = lock.withLock {
        check(!closed)
        checkRange(source.size, offset, count)
        currentCoroutineContext().ensureActive()
        budget.reserveInput(count)
        source as BufferedArchiveSource
    }

    private inner class Slice(
        private val base: Long,
        override val size: Long,
        private val depth: Int,
    ) : BoundedSource {
        override val maxWindowBytes get() = budget.maxWindowBytes

        override val supportsRanges get() = source is RangeSource

        override suspend fun batch(ranges: List<ReadRange>, headroom: Long): BinaryReader? {
            val ranged = source as? RangeSource ?: return null
            val context = currentCoroutineContext()
            var total = 0
            val absolute = ranges.map {
                checkRange(size, it.offset, it.count.toLong())
                require(it.count <= maxWindowBytes && it.count <= Int.MAX_VALUE - total)
                total += it.count
                ReadRange(base + it.offset, it.count)
            }
            lock.withLock {
                check(!closed)
                context.ensureActive()
                if (budget.inputLeft - total < headroom) return null
                budget.reserveInput(total.toLong())
            }
            val data = ranged.readRanges(absolute)
            context.ensureActive()
            check(data.size == total) { "Short batch read" }
            return BinaryReader(data)
        }

        override fun bytesInPage(offset: Long): Int {
            checkRange(size, offset, 0)
            return minOf(size - offset, pageSize - (base + offset) % pageSize).toInt()
        }

        override fun slice(offset: Long, length: Long): BoundedSource {
            check(!closed)
            checkRange(size, offset, length)
            if (depth >= budget.maxDepth) throw BudgetExceeded(Limit.DEPTH)
            return Slice(base + offset, length, depth + 1)
        }

        /** Align to the archive for reuse across slices, but never fetch outside the slice. */
        private suspend fun page(position: Long, needed: Int, later: Int): Page {
            val key = position - position % pageSize
            val cached = pages[key]
            if (cached != null && cached.start <= position && position + needed <= cached.end) {
                pages.remove(key)
                pages[key] = cached
                return cached
            }

            val start = maxOf(base, key)
            val length = minOf(base + size - start, pageSize - (start - key)).toInt()
            // Leave enough input for the remainder of this window before prefetching.
            val prefetch = length.toLong() + later <= budget.inputLeft
            val fetchStart = if (prefetch) start else position
            val count = if (prefetch) length else needed
            budget.reserveInput(count.toLong())
            val data = source.readAt(fetchStart, count)
            currentCoroutineContext().ensureActive()
            check(data.size == count) { "Short archive read" }
            pages.remove(key)
            if (pages.size == maxPages) pages.remove(pages.keys.first())
            return Page(fetchStart, data).also { pages[key] = it }
        }

        /** Copy a complete, dense range into a traversal-owned buffer. Sparse readers
         * keep the shared page cache when direct I/O or sufficient headroom is unavailable. */
        override suspend fun tryReadFully(buffer: () -> ByteArray): ByteArray? = lock.withLock {
            check(!closed)
            val buffered = source as? BufferedArchiveSource ?: return null
            // Retain enough quota for one more pass over the archive before opting in.
            if (budget.inputLeft - size < source.size) return null
            val context = currentCoroutineContext()
            context.ensureActive()
            val destination = buffer()
            require(size <= destination.size)
            budget.reserveInput(size)
            buffered.readInto(base, destination, size.toInt())
            context.ensureActive()
            destination
        }

        override suspend fun pageWindow(offset: Long, count: Int): PageWindow = lock.withLock {
            check(!closed)
            currentCoroutineContext().ensureActive()
            require(count in 1..bytesInPage(offset))
            val cached = page(base + offset, count, 0)
            // The page may have been populated by a parent or a sibling. Clip both ends.
            val start = maxOf(base, cached.start)
            val end = minOf(base + size, cached.end)
            PageWindow(start - base, BinaryReader(cached.bytes, (start - cached.start).toInt(), (end - start).toInt()))
        }

        override suspend fun window(offset: Long, count: Int): BinaryReader = lock.withLock {
            check(!closed)
            checkRange(size, offset, count.toLong())
            if (count > budget.maxWindowBytes) throw BudgetExceeded(Limit.WINDOW)
            val context = currentCoroutineContext()
            context.ensureActive()
            if (count == 0) return BinaryReader(byteArrayOf())
            var copied = 0
            var result: ByteArray? = null
            while (copied < count) {
                context.ensureActive()
                val position = base + offset + copied
                val n = minOf(count - copied, pageSize - (position % pageSize).toInt())
                val page = page(position, n, count - copied - n)
                val index = (position - page.start).toInt()
                if (n == count) return BinaryReader(page.bytes, index, count)
                if (result == null) result = ByteArray(count)
                page.bytes.copyInto(result, copied, index, index + n)
                copied += n
            }
            BinaryReader(checkNotNull(result))
        }

        /** Reserve the compressed range up front. A failed or cancelled decode still costs input. */
        private suspend fun reserve(offset: Long, count: Long) = lock.withLock {
            check(!closed)
            checkRange(size, offset, count)
            currentCoroutineContext().ensureActive()
            budget.reserveInput(count)
        }

        override fun blockInflater(): BlockInflater? {
            val inflater = (source as? BufferedArchiveSource)?.blockInflater() ?: return null
            return BlockInflater { offset, count, consume ->
                reserve(offset, count)
                val context = currentCoroutineContext()
                inflater.inflate(base + offset, count) { reader ->
                    consume(BlockReader { block ->
                        context.ensureActive()
                        val n = reader.read(block)
                        lock.withLock { budget.chargeOutput(n) }
                        context.ensureActive()
                        n
                    })
                }
            }
        }

        @OptIn(io.github.libchecker.kapk.spi.InternalDecoderApi::class)
        override suspend fun inflateInto(
            offset: Long, count: Long, bytes: ByteArray, length: Int,
            workspace: InflateWorkspace?, consume: (Int, Int) -> Unit,
        ): Int {
            val context = currentCoroutineContext()
            val target = InflateTarget(bytes, length, { n ->
                context.ensureActive()
                lock.withLock { budget.chargeOutput(n) }
            }, consume)
            reserve(offset, count)
            if (workspace != null && bulkLimit > 0 && source is BufferedArchiveSource) {
                workspace.tryInflate(source, base + offset, count, bytes, length, bulkLimit, budget, consume)?.let {
                    context.ensureActive()
                    return it
                }
            }
            source.inflateInto(base + offset, count, target)
            context.ensureActive()
            return target.written
        }

        override suspend fun inflateTo(offset: Long, count: Long, prefix: Boolean, emit: suspend (ByteArray) -> Unit) {
            val context = currentCoroutineContext()
            reserve(offset, count)
            val deliver: suspend (ByteArray) -> Unit = { chunk ->
                context.ensureActive()
                lock.withLock { budget.chargeOutput(chunk.size) }
                emit(chunk)
            }
            if (prefix && source is RangeSource) source.inflatePrefix(base + offset, count, deliver)
            else source.inflateTo(base + offset, count, deliver)
        }
    }

    override fun close() {
        closed = true
        pages.clear()
    }
}
