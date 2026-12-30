package io.github.libchecker.kapk.io

internal actual suspend fun BufferedArchiveSource.inflateBuffered(offset: Long, count: Long, target: InflateTarget) =
    inflateTo(offset, count) { target.accept(it.size, it) }

internal actual fun BufferedArchiveSource.blockInflater(inputSize: Int): BlockInflater? = null
