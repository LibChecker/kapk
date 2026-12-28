package io.github.libchecker.kapk.io

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okio.Buffer
import okio.EOFException
import okio.FileSystem
import okio.ForwardingSource
import okio.Inflater
import okio.Path
import okio.Source
import okio.Timeout
import okio.inflate
import okio.use

internal class FileArchiveSource(fileSystem: FileSystem, path: Path) : BufferedArchiveSource {
    private val handle = fileSystem.openReadOnly(path)
    override val size = try {
        handle.size()
    } catch (failure: Throwable) {
        handle.close()
        throw failure
    }

    override suspend fun readAt(offset: Long, count: Int): ByteArray {
        checkRange(size, offset, count.toLong())
        return ByteArray(count).also { readInto(offset, it, count) }
    }

    override suspend fun readInto(offset: Long, destination: ByteArray, count: Int) {
        checkRange(size, offset, count.toLong())
        require(count <= destination.size)
        val context = currentCoroutineContext()
        context.ensureActive()
        if (count == 0) {
            handle.size() // Also enforce the closed-handle check for an empty range.
            return
        }
        var done = 0
        while (done < count) {
            context.ensureActive()
            val n = handle.read(offset + done, destination, done, minOf(count - done, 65536))
            if (n <= 0) throw EOFException()
            done += n
        }
    }

    override suspend fun inflateTo(offset: Long, count: Long, emit: suspend (ByteArray) -> Unit) {
        checkRange(size, offset, count)
        handle.source(offset).inflateRaw(count, emit)
    }

    override fun close() = handle.close()
}

internal expect fun endOfCompressedInput(): Long

internal actual suspend fun inflateBytes(
    bytes: ByteArray,
    offset: Int,
    count: Int,
    emit: suspend (ByteArray) -> Unit,
) {
    val input = object : Source {
        private var position = offset

        override fun read(sink: Buffer, byteCount: Long): Long {
            val n = minOf(byteCount, (offset + count - position).toLong()).toInt()
            if (n == 0) return -1
            sink.write(bytes, position, n)
            position += n
            return n.toLong()
        }

        override fun timeout() = Timeout.NONE
        override fun close() = Unit
    }
    input.inflateRaw(count.toLong(), emit)
}

private suspend fun Source.inflateRaw(count: Long, emit: suspend (ByteArray) -> Unit) {
    val context = currentCoroutineContext()
    val compressed = object : ForwardingSource(this) {
        var remaining = count

        override fun read(sink: Buffer, byteCount: Long): Long {
            context.ensureActive()
            if (remaining == 0L) return endOfCompressedInput()
            val n = super.read(sink, minOf(byteCount, remaining))
            if (n < 0) throw EOFException()
            remaining -= n
            return n
        }
    }
    compressed.inflate(Inflater(true)).use { input ->
        val output = Buffer()
        while (true) {
            context.ensureActive()
            val n = input.read(output, 8192L)
            if (n == -1L) break
            emit(output.readByteArray())
        }
    }
}
