package io.github.libchecker.kapk.binary

import io.github.libchecker.kapk.io.BinaryReader
import io.github.libchecker.kapk.io.BoundedSource
import io.github.libchecker.kapk.io.checkRange

/** Absolute access within one Android resource or XML file. */
internal fun interface BinaryInput {
    suspend fun read(offset: Long, count: Int): BinaryReader
}

internal fun ByteArray.binaryInput() = BinaryInput { offset, count ->
    checkRange(size.toLong(), offset, count.toLong())
    BinaryReader(this, offset.toInt(), count)
}

internal fun BoundedSource.binaryInput() = BinaryInput { offset, count ->
    checkRange(size, offset, count.toLong())
    if (count <= maxWindowBytes) {
        window(offset, count)
    } else {
        val buffer = ByteArray(count)
        var cursor = 0
        while (cursor < count) {
            val n = minOf(maxWindowBytes, count - cursor)
            window(offset + cursor, n).readBytes(n).copyInto(buffer, cursor)
            cursor += n
        }
        BinaryReader(buffer)
    }
}

internal class Chunk private constructor(
    val file: BinaryInput,
    val type: Int,
    val start: Long,
    val headerSize: Int,
    val size: Long,
) {
    val body = start + headerSize
    val end = start + size

    suspend fun read(relative: Long, count: Int): BinaryReader {
        checkRange(size, relative, count.toLong())
        return file.read(start + relative, count)
    }

    companion object {
        suspend fun read(file: BinaryInput, start: Long, end: Long): Chunk {
            checkRange(end, start, 8)
            val header = file.read(start, 8)
            val type = header.readU16Le()
            val headerSize = header.readU16Le()
            val size = header.readU32Le()
            require(headerSize >= 8 && size in headerSize.toLong()..(end - start)) {
                "Invalid chunk bounds at $start"
            }
            return Chunk(file, type, start, headerSize, size)
        }
    }
}

internal fun Long.checkedInt(): Int {
    require(this in 0..Int.MAX_VALUE.toLong())
    return toInt()
}
