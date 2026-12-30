package io.github.libchecker.kapk.io

/** A borrowed destination. The usable range can be smaller than the reused array. */
internal class InflateTarget(
    val bytes: ByteArray,
    val length: Int,
    private val charge: suspend (Int) -> Unit,
    private val consume: (Int, Int) -> Unit,
) {
    init {
        require(length in 0..bytes.size)
    }

    var written: Int = 0
        private set
    val remaining get() = length - written

    /** Direct inflaters have already written into bytes. Stream adapters pass a private chunk. */
    suspend fun accept(count: Int, chunk: ByteArray? = null) {
        charge(count)
        require(count in 0..remaining) { "ZIP entry exceeds declared size" }
        if (chunk != null) chunk.copyInto(bytes, written, 0, count)
        consume(written, count)
        written += count
    }
}

/** File and memory sources can fill the inflater's private input block without a temporary copy. */
internal interface BufferedArchiveSource : ArchiveSource {
    suspend fun readInto(offset: Long, destination: ByteArray, count: Int)

    override suspend fun inflateInto(offset: Long, count: Long, target: InflateTarget) =
        inflateBuffered(offset, count, target)
}

internal expect suspend fun BufferedArchiveSource.inflateBuffered(offset: Long, count: Long, target: InflateTarget)

/** Private to one traversal. A block is borrowed only until the next read. */
internal fun interface BlockReader {
    /** Returns zero only at the end of the DEFLATE stream. */
    suspend fun read(destination: ByteArray): Int
}

internal fun interface BlockInflater {
    suspend fun inflate(offset: Long, count: Long, consume: suspend (BlockReader) -> Boolean): Boolean
}

internal expect fun BufferedArchiveSource.blockInflater(inputSize: Int): BlockInflater?
