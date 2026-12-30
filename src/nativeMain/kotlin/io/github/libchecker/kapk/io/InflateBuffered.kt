@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.libchecker.kapk.io

import kotlinx.cinterop.*
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import platform.zlib.*

private const val BLOCK = 64 * 1024

internal actual suspend fun BufferedArchiveSource.inflateBuffered(
    offset: Long, count: Long, target: InflateTarget,
) {
    withInflater(offset, count, ByteArray(minOf(count, BLOCK.toLong()).toInt())) { reader ->
        while (true) {
            val n = if (target.remaining == 0) reader.read(ByteArray(1), 0, 1)
            else reader.read(target.bytes, target.written, minOf(BLOCK, target.remaining))
            if (n == 0) break
            target.accept(n)
        }
    }
}

private suspend inline fun <T> BufferedArchiveSource.withInflater(
    offset: Long, count: Long, input: ByteArray, consume: (RawInflater) -> T,
): T = memScoped {
    checkRange(size, offset, count)
    val stream = alloc<z_stream>()
    stream.zalloc = null
    stream.zfree = null
    stream.opaque = null
    stream.avail_in = 0u
    stream.next_in = null
    check(inflateInit2_(stream.ptr, -15, zlibVersion(), sizeOf<z_stream>().toInt()) == Z_OK)
    try {
        consume(RawInflater(this@withInflater, stream, offset, count, input))
    } finally {
        inflateEnd(stream.ptr)
    }
}

private class RawInflater(
    private val source: BufferedArchiveSource,
    private val stream: z_stream,
    private val offset: Long,
    private val count: Long,
    private val input: ByteArray,
) {
    private var supplied = 0L
    private var limit = 0
    private var finished = false

    suspend fun read(bytes: ByteArray, at: Int, length: Int): Int {
        val context = currentCoroutineContext()
        while (!finished) {
            context.ensureActive()
            if (stream.avail_in == 0u && supplied < count) {
                limit = minOf(count - supplied, input.size.toLong()).toInt()
                source.readInto(offset + supplied, input, limit)
                supplied += limit
                stream.avail_in = limit.toUInt()
            }
            val available = stream.avail_in.toInt()
            // Rebind both pointers on every call. Neither array stays pinned during suspension.
            val result = input.usePinned { src ->
                bytes.usePinned { dst ->
                    stream.next_in = if (available == 0) null else src.addressOf(limit - available).reinterpret()
                    stream.next_out = dst.addressOf(at).reinterpret()
                    stream.avail_out = length.toUInt()
                    val status = inflate(stream.ptr, Z_NO_FLUSH)
                    stream.next_in = null
                    stream.next_out = null
                    status
                }
            }
            finished = result == Z_STREAM_END
            require(finished || result == Z_OK) { "Invalid or truncated DEFLATE stream" }
            val n = length - stream.avail_out.toInt()
            if (n > 0) return n
            require(finished || stream.avail_in.toInt() < available) { "DEFLATE made no progress" }
        }
        return 0
    }
}

internal actual fun BufferedArchiveSource.blockInflater(inputSize: Int): BlockInflater? {
    val input = ByteArray(inputSize)
    return BlockInflater { offset, count, consume ->
        withInflater(offset, count, input) { reader ->
            consume(BlockReader { destination -> reader.read(destination, 0, destination.size) })
        }
    }
}
