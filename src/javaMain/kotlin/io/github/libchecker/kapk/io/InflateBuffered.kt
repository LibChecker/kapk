package io.github.libchecker.kapk.io

import java.util.zip.DataFormatException
import java.util.zip.Inflater
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal const val INFLATE_BLOCK = 64 * 1024

/** Only used for complete, bounded reads. Streaming callbacks keep receiving independent chunks. */
internal actual suspend fun BufferedArchiveSource.inflateBuffered(
    offset: Long,
    count: Long,
    target: InflateTarget,
) {
    checkRange(size, offset, count)
    val context = currentCoroutineContext()
    val input = ByteArray(minOf(count, INFLATE_BLOCK.toLong()).toInt())
    val inflater = Inflater(true)
    var supplied = 0L
    try {
        while (!inflater.finished()) {
            context.ensureActive()
            if (inflater.needsInput() && supplied < count) {
                val n = minOf(input.size.toLong(), count - supplied).toInt()
                readInto(offset + supplied, input, n)
                inflater.setInput(input, 0, n)
                supplied += n
            }
            // A stream can still need a final block after producing the declared length.
            // Probe into a separate byte even when the destination is a larger pooled array.
            val n = if (target.remaining == 0) inflater.inflate(ByteArray(1))
            else inflater.inflate(target.bytes, target.written, minOf(INFLATE_BLOCK, target.remaining))
            when {
                n > 0 -> target.accept(n)
                inflater.finished() -> break
                inflater.needsInput() -> require(supplied < count) { "Truncated DEFLATE stream" }
                else -> throw IllegalArgumentException("DEFLATE made no progress")
            }
        }
    } catch (e: DataFormatException) {
        throw IllegalArgumentException("Invalid DEFLATE stream", e)
    } finally {
        inflater.end()
    }
}

/** Reuse the input workspace across entries, but scope zlib state to one physical stream. */
internal actual fun BufferedArchiveSource.blockInflater(): BlockInflater? {
    val input = ByteArray(INFLATE_BLOCK)
    return BlockInflater { offset, count, consume ->
        checkRange(size, offset, count)
        val context = currentCoroutineContext()
        val inflater = Inflater(true)
        var supplied = 0L
        try {
            consume(BlockReader { destination ->
                var n = 0
                while (n == 0 && !inflater.finished()) {
                    context.ensureActive()
                    if (inflater.needsInput() && supplied < count) {
                        val length = minOf(input.size.toLong(), count - supplied).toInt()
                        readInto(offset + supplied, input, length)
                        inflater.setInput(input, 0, length)
                        supplied += length
                    }
                    n = try {
                        inflater.inflate(destination)
                    } catch (e: DataFormatException) {
                        throw IllegalArgumentException("Invalid DEFLATE stream", e)
                    }
                    if (n == 0 && !inflater.finished()) {
                        require(inflater.needsInput() && supplied < count) { "Invalid or truncated DEFLATE stream" }
                    }
                }
                n
            })
        } finally {
            inflater.end()
        }
    }
}
