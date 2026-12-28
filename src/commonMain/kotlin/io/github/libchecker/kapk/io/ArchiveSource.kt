package io.github.libchecker.kapk.io

internal interface ArchiveSource : AutoCloseable {
    val size: Long

    /** Reads the entire range or fails, including when the underlying file shrinks. */
    suspend fun readAt(offset: Long, count: Int): ByteArray

    /** Inflates a raw DEFLATE range. The output limit applies to actual bytes produced. */
    suspend fun inflate(offset: Long, count: Int, maxOutput: Int): ByteArray
}

internal fun checkRange(size: Long, offset: Long, count: Int) {
    require(count >= 0 && offset >= 0 && offset <= size - count)
}

internal class OutputLimitExceeded : Exception("DEFLATE output exceeds the configured limit")
