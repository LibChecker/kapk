package io.github.libchecker.kapk.binary

import io.github.libchecker.kapk.ApkArchive
import io.github.libchecker.kapk.zip.ZipEntry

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
