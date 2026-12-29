package io.github.libchecker.kapk

import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream

/** Consume exactly one raw block on success. Keep only the requested range and leave the input open. */
@Throws(IOException::class)
fun InputStream.readLz4Block(
    packedSize: Int, size: Int, skip: Int, target: ByteArray,
    offset: Int = 0, count: Int = target.size - offset,
) {
    val input = DataInputStream(this)
    Lz4Block.copy(packedSize, size, skip, target, offset, count) { bytes, length ->
        input.readFully(bytes, 0, length)
    }
}
