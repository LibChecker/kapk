package io.github.libchecker.kapk.binary

import io.github.libchecker.kapk.ApkArchive
import io.github.libchecker.kapk.io.BinaryReader
import io.github.libchecker.kapk.io.BoundedSource
import io.github.libchecker.kapk.io.PageWindow
import io.github.libchecker.kapk.io.checkRange
import io.github.libchecker.kapk.zip.ZipEntry
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Stored entries are paged. Only requests for random access to compressed data need buffering. */
internal suspend fun ApkArchive.binaryInput(entry: ZipEntry): BinaryInput =
    if (entry.method == 0) zip.storedSource(entry).binaryInput()
    else zip.readBytes(entry, options.maxBufferBytes).binaryInput()

private class PrefixComplete : Exception()

/** A prefix says nothing about the entry's trailing data or CRC. */
internal suspend fun ApkArchive.prefix(entry: ZipEntry, length: Int): ByteArray {
    val size = minOf(entry.size, length.toLong()).toInt()
    if (entry.method == 0) return zip.storedSource(entry).window(0, size).readBytes(size)
    val bytes = ByteArray(size)
    var consumed = 0
    try {
        zip.readTo(entry) {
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

internal suspend fun ApkArchive.dexInput(entry: ZipEntry): BinaryInput =
    if (entry.method == 0) DexPageInput(zip.storedSource(entry)) else binaryInput(entry)
