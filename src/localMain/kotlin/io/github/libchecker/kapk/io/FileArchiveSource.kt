package io.github.libchecker.kapk.io

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okio.Buffer
import okio.EOFException
import okio.FileSystem
import okio.ForwardingSource
import okio.Inflater
import okio.Path
import okio.inflate
import okio.use

internal class FileArchiveSource(fileSystem: FileSystem, path: Path) : ArchiveSource {
    private val handle = fileSystem.openReadOnly(path)
    override val size = try {
        handle.size()
    } catch (failure: Throwable) {
        handle.close()
        throw failure
    }

    override suspend fun readAt(offset: Long, count: Int): ByteArray {
        checkRange(size, offset, count)
        val context = currentCoroutineContext()
        context.ensureActive()
        if (count == 0) {
            handle.size() // Also enforce the closed-handle check for an empty range.
            return byteArrayOf()
        }
        val bytes = ByteArray(count)
        var done = 0
        while (done < count) {
            context.ensureActive()
            val n = handle.read(offset + done, bytes, done, minOf(count - done, 65536))
            if (n <= 0) throw EOFException()
            done += n
        }
        return bytes
    }

    override suspend fun inflate(offset: Long, count: Int, maxOutput: Int): ByteArray {
        checkRange(size, offset, count)
        require(maxOutput >= 0)
        val context = currentCoroutineContext()
        val compressed = object : ForwardingSource(handle.source(offset)) {
            var remaining = count.toLong()

            override fun read(sink: Buffer, byteCount: Long): Long {
                context.ensureActive()
                if (remaining == 0L) return endOfCompressedInput()
                val n = super.read(sink, minOf(byteCount, remaining))
                if (n < 0) throw EOFException()
                remaining -= n
                return n
            }
        }
        return compressed.inflate(Inflater(true)).use { input ->
            val output = Buffer()
            while (true) {
                context.ensureActive()
                val n = input.read(output, minOf(8192L, maxOutput - output.size + 1))
                if (n == -1L) break
                if (output.size > maxOutput) throw OutputLimitExceeded()
            }
            output.readByteArray()
        }
    }

    override fun close() = handle.close()
}

internal expect fun endOfCompressedInput(): Long
