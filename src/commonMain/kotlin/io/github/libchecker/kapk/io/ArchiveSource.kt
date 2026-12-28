package io.github.libchecker.kapk.io

internal interface ArchiveSource : AutoCloseable {
    val size: Long

    /** Reads the entire range or fails, including when the underlying file shrinks. */
    suspend fun readAt(offset: Long, count: Int): ByteArray

    /** Delivers raw DEFLATE output in order. Each call has its own inflater. */
    suspend fun inflateTo(offset: Long, count: Long, emit: suspend (ByteArray) -> Unit)

    suspend fun inflateInto(offset: Long, count: Long, target: InflateTarget) =
        inflateTo(offset, count) { target.accept(it.size, it) }
}

internal fun checkRange(size: Long, offset: Long, count: Long) {
    require(size >= 0 && count >= 0 && offset >= 0 && offset <= size - count)
}

internal expect suspend fun inflateBytes(
    bytes: ByteArray,
    offset: Int,
    count: Int,
    emit: suspend (ByteArray) -> Unit,
)
