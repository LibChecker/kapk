package io.github.libchecker.kapk.binary

import io.github.libchecker.kapk.ApkEntry
import io.github.libchecker.kapk.ApkArchive
import io.github.libchecker.kapk.io.BinaryReader
import io.github.libchecker.kapk.io.BoundedSource
import io.github.libchecker.kapk.io.BudgetExceeded
import io.github.libchecker.kapk.io.InflateWorkspace
import io.github.libchecker.kapk.io.Limit
import io.github.libchecker.kapk.io.PageWindow
import io.github.libchecker.kapk.io.checkRange
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Stored entries are paged. Only requests for random access to compressed data need buffering. */
internal suspend fun ApkArchive.binaryInput(entry: ApkEntry): BinaryInput =
    if (entry.method == 0) zip.storedSource(entry).binaryInput()
    else zip.readBytes(entry, options.maxBufferBytes).binaryInput()

private class PrefixComplete : Exception()

/** A prefix says nothing about the entry's trailing data or CRC. */
internal suspend fun ApkArchive.prefix(entry: ApkEntry, length: Int, header: BinaryReader? = null): ByteArray {
    val size = minOf(entry.size, length.toLong()).toInt()
    if (entry.isStored) {
        val source = zip.storedSource(entry, header)
        if (size <= source.maxWindowBytes) return source.window(0, size).readBytes(size)
        val result = ByteArray(size)
        var at = 0
        while (at < size) {
            val count = minOf(size - at, source.bytesInPage(at.toLong()))
            source.window(at.toLong(), count).readInto(result, at, count)
            at += count
        }
        return result
    }
    val bytes = ByteArray(size)
    var consumed = 0
    try {
        zip.readTo(entry, header, prefix = size < entry.size) {
            val n = minOf(size - consumed, it.size)
            it.copyInto(bytes, consumed, 0, n)
            consumed += n
            if (consumed == size && size < entry.size) throw PrefixComplete()
        }
    } catch (_: PrefixComplete) {
        // Only this reader creates the private signal. Cancellation and I/O errors propagate.
    }
    require(consumed == size)
    return bytes
}

/** A DEX reader interleaves a few hot tables. Pin immutable slices only for the reader's lifetime. */
internal class DexPageInput(private val source: BoundedSource) : BinaryInput {
    private val fallback = source.binaryInput()
    private val windows = arrayOfNulls<PageWindow>(4)
    private var next = 0

    /** Class, type, string and payload pages alternate for each class definition.
     * Consume this cursor immediately. A later lookup can seek it again. */
    suspend fun cursor(slot: Int, offset: Long, count: Int): BinaryReader {
        var page = windows[slot]
        if (page == null || offset < page.offset || offset - page.offset > page.reader.size - count) {
            if (count > source.bytesInPage(offset)) return fallback.read(offset, count)
            page = source.pageWindow(offset, count)
            windows[slot] = page
        }
        page.reader.seek((offset - page.offset).toInt())
        return page.reader
    }

    override suspend fun read(offset: Long, count: Int): BinaryReader {
        currentCoroutineContext().ensureActive()
        checkRange(source.size, offset, count.toLong())
        for (window in windows) {
            if (window == null) continue
            val relative = offset - window.offset
            if (relative >= 0 && relative <= window.reader.size - count) {
                return window.reader.windowAt(relative.toInt(), count)
            }
        }
        if (count == 0 || count > source.bytesInPage(offset)) return fallback.read(offset, count)
        val window = source.pageWindow(offset, count)
        windows[next] = window
        next = (next + 1) % windows.size
        return window.reader.windowAt((offset - window.offset).toInt(), count)
    }
}

internal suspend fun ApkArchive.dexInput(entry: ApkEntry): BinaryInput =
    if (entry.method == 0) DexPageInput(zip.storedSource(entry)) else binaryInput(entry)

/** One workspace per traversal. No array is shared with openDex or a concurrent query. */
internal class DexBuffer(
    private val archive: ApkArchive,
    private val capacity: Int = 0,
    private val compressed: InflateWorkspace? = null,
) {
    private var buffer: ByteArray? = null

    private fun workspace(size: Int): ByteArray {
        buffer?.takeIf { it.size >= size }?.let { return it }
        buffer = null
        val length = maxOf(capacity, size)
        if (length > archive.options.maxBufferBytes) throw BudgetExceeded(Limit.WINDOW)
        return ByteArray(length).also { buffer = it }
    }

    suspend fun read(entry: ApkEntry, dense: Boolean = false): BinaryInput {
        if (entry.isStored) {
            val source = archive.zip.storedSource(entry)
            // Dense annotation scans interleave more tables than the page cache can pin.
            if (dense && entry.size <= archive.options.maxBufferBytes) {
                val size = entry.size.toInt()
                source.tryReadFully { workspace(size) }?.let { return MemoryInput(it, size) }
            }
            return DexPageInput(source)
        }
        if (!entry.isDeflated) return archive.dexInput(entry)
        if (entry.size > archive.options.maxBufferBytes) throw BudgetExceeded(Limit.WINDOW)
        val size = entry.size.toInt()
        val output = workspace(size)
        archive.zip.readDeflated(entry, output, compressed)
        return MemoryInput(output, size)
    }
}
