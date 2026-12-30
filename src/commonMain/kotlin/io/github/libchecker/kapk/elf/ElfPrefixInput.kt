package io.github.libchecker.kapk.elf

import io.github.libchecker.kapk.ApkEntryReader
import io.github.libchecker.kapk.binary.BinaryInput
import io.github.libchecker.kapk.io.BinaryReader
import io.github.libchecker.kapk.io.BudgetExceeded
import io.github.libchecker.kapk.io.Limit
import io.github.libchecker.kapk.io.checkRange
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Inflate once, only as far as the requested header. Extended program-header counts
 * can require a section header before returning to the earlier program table.
 * Allocate incrementally so an untrusted offset never triggers a large allocation.
 */
internal class ElfPrefixInput(
    private val reader: ApkEntryReader,
    private val size: Long,
    maxBytes: Int,
) : BinaryInput {
    private val limit = minOf(maxBytes.toLong(), size).toInt()
    private val pages = mutableListOf<ByteArray>()
    private var filled = 0

    override suspend fun read(offset: Long, count: Int): BinaryReader {
        currentCoroutineContext().ensureActive()
        checkRange(size, offset, count.toLong())
        if (offset + count > limit) throw BudgetExceeded(Limit.WINDOW)
        val start = offset.toInt()
        val end = start + count
        while (filled < end) {
            val pos = filled % PAGE
            if (pos == 0) pages.add(ByteArray(minOf(PAGE, limit - filled)))
            val n = reader.read(pages.last(), pos, minOf(end - filled, PAGE - pos))
            require(n > 0) { "Truncated ELF header" }
            filled += n
        }
        if (count == 0) return BinaryReader(byteArrayOf())
        val page = pages[start / PAGE]
        val at = start % PAGE
        if (count <= page.size - at) return BinaryReader(page, at, count)
        val bytes = ByteArray(count)
        var copied = 0
        while (copied < count) {
            val pos = (start + copied) % PAGE
            val n = minOf(count - copied, PAGE - pos)
            pages[(start + copied) / PAGE].copyInto(bytes, copied, pos, pos + n)
            copied += n
        }
        return BinaryReader(bytes)
    }

    private companion object {
        const val PAGE = 4096
    }
}
