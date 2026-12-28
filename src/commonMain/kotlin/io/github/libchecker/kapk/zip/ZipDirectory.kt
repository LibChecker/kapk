package io.github.libchecker.kapk.zip

import io.github.libchecker.kapk.io.BinaryReader
import io.github.libchecker.kapk.io.BoundedSource
import io.github.libchecker.kapk.io.checkRange
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal const val MAX32 = 0xffffffffL
private const val END_SIZE = 22
private const val LOCATOR_SIZE = 20
private const val ZIP64_END_SIZE = 56

internal data class ZipDirectory(val offset: Long, val size: Long, val count: Long, val zip64: Boolean)

// A ZIP field may span several windows, even with the default 64 KiB window limit.
internal suspend fun BoundedSource.field(offset: Long, length: Int): BinaryReader {
    if (length <= maxWindowBytes) return window(offset, length)
    checkRange(size, offset, length.toLong())
    val bytes = ByteArray(length)
    var copied = 0
    while (copied < length) {
        val n = minOf(length - copied, maxWindowBytes)
        window(offset + copied, n).readBytes(n).copyInto(bytes, copied)
        copied += n
    }
    return BinaryReader(bytes)
}

internal suspend fun BoundedSource.readDirectory(): ZipDirectory {
    require(size >= END_SIZE) { "Missing ZIP end record" }
    val first = maxOf(0L, size - END_SIZE - 0xffff)
    var last = size - END_SIZE
    val context = currentCoroutineContext()
    while (last >= first) {
        val start = maxOf(first, last - 4095)
        val tail = field(start, (last - start).toInt() + END_SIZE)
        for (i in (last - start).toInt() downTo 0) {
            if (i % 512 == 0) context.ensureActive()
            tail.seek(i)
            if (tail.readU32Le() != 0x06054b50L) continue
            tail.seek(i + 20)
            val end = start + i
            if (tail.readU16Le().toLong() != size - end - END_SIZE) continue
            tail.seek(i + 4)
            // A signature inside the comment can also have a plausible comment length.
            try {
                return directoryAt(end, tail)
            } catch (failure: IllegalArgumentException) {
                if (start == first && i == 0) throw failure
            }
        }
        last = start - 1
    }
    throw IllegalArgumentException("Missing or invalid ZIP end record")
}

private suspend fun BoundedSource.directoryAt(end: Long, record: BinaryReader): ZipDirectory {
    val disk = record.readU16Le()
    val centralDisk = record.readU16Le()
    val onDisk = record.readU16Le()
    val count = record.readU16Le()
    val length = record.readU32Le()
    val offset = record.readU32Le()
    // The last directory comment can begin with the locator signature.
    if (offset != MAX32 && length != MAX32 && offset == end - length) {
        require(disk == 0 && centralDisk == 0 && onDisk == count)
        require(count <= length / 46 && (count != 0 || length == 0L))
        return ZipDirectory(offset, length, count.toLong(), false)
    }

    val locatorAt = end - LOCATOR_SIZE
    require(locatorAt >= 0)
    val locator = field(locatorAt, LOCATOR_SIZE)
    require(locator.readU32Le() == 0x07064b50L)
    require(locator.readU32Le() == 0L)
    val at = locator.readOffsetLe()
    require(locator.readU32Le() == 1L && at <= locatorAt - ZIP64_END_SIZE)
    val extended = field(at, ZIP64_END_SIZE)
    require(extended.readU32Le() == 0x06064b50L)
    require(extended.readOffsetLe() == locatorAt - at - 12)
    extended.skip(4)
    require(extended.readU32Le() == 0L && extended.readU32Le() == 0L)
    val entriesOnDisk = extended.readOffsetLe()
    val entries = extended.readOffsetLe()
    val bytes = extended.readOffsetLe()
    val start = extended.readOffsetLe()
    require(entriesOnDisk == entries && start == at - bytes && entries <= bytes / 46)
    require((disk == 0 || disk == 0xffff) && (centralDisk == 0 || centralDisk == 0xffff))
    require(onDisk == 0xffff || onDisk.toLong() == entries)
    require(count == 0xffff || count.toLong() == entries)
    require(length == MAX32 || length == bytes)
    require(offset == MAX32 || offset == start)
    return ZipDirectory(start, bytes, entries, true)
}
