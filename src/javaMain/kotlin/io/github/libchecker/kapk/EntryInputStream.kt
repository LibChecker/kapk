package io.github.libchecker.kapk

import io.github.libchecker.kapk.io.BufferedArchiveSource
import io.github.libchecker.kapk.io.INFLATE_BLOCK
import io.github.libchecker.kapk.io.PullInflater
import io.github.libchecker.kapk.zip.crc32
import java.io.IOException
import java.io.InputStream
import java.nio.charset.Charset
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock

/** Decode only otherwise undecodable names. Unicode extra fields and valid UTF-8 take precedence. */
fun ApkEntry.nameOrDecode(fallback: Charset): String = nameOrElse { String(it, fallback) }

/** Blocking, single-consumer stream. Close it before closing the archive. Read through EOF to verify CRC. */
fun ApkArchive.openInputStream(entry: ApkEntry): InputStream {
    checkOpen()
    zip.requireOwned(entry)
    if (entry.isDeflated && entry.flags and 0x41 == 0 && supportsReadAhead) {
        return DeflatedStream(this, entry)
    }
    return EntryInputStream(ApkEntryReader(this, entry, CoroutineScope(Dispatchers.Unconfined)))
}

private class EntryInputStream(private val reader: ApkEntryReader) : InputStream() {
    private val single = ByteArray(1)

    override fun read(): Int = if (read(single, 0, 1) < 0) -1 else single[0].toInt() and 255

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (off < 0 || len < 0 || off > b.size - len) throw IndexOutOfBoundsException()
        return io {
            reader.checkOpen()
            if (len == 0 || reader.available > 0) reader.copyBuffered(b, off, len)
            else runBlocking { reader.read(b, off, len) }
        }
    }

    override fun available(): Int = io {
        reader.checkOpen()
        reader.available
    }

    override fun close() {
        reader.close()
        runBlocking { reader.join() }
    }

    private inline fun io(block: () -> Int): Int = try {
        block()
    } catch (e: ApkException) {
        throw IOException(e.message, e)
    } catch (e: IllegalStateException) {
        throw IOException(e.message, e)
    }
}

/** Block only on compressed input or a contended budget. Never expose uncharged output. */
private class DeflatedStream(private val archive: ApkArchive, private val entry: ApkEntry) : InputStream() {
    private val output = ByteArray(8192)
    private var position = 0
    private var limit = 0
    private var delivered = 0L
    private val crc = crc32()
    private var cursor: PullInflater? = null
    private lateinit var source: BufferedArchiveSource
    private var eof = false
    private var closed = false
    private var failure: IOException? = null

    private fun start(): PullInflater = runBlocking {
        val offset = archive.zip.dataOffset(entry)
        source = archive.session.reserveStream(offset, entry.compressedSize)
        PullInflater(offset, entry.compressedSize, ByteArray(INFLATE_BLOCK)).also { cursor = it }
    }

    private fun fill(): Boolean {
        if (position < limit) return true
        if (eof) return false
        try {
            val input = cursor ?: start()
            val n = input.read(output) { at, bytes, size ->
                runBlocking { source.readInto(at, bytes, size) }
            }
            if (n == 0) {
                release()
                archive.zip.verify(entry, delivered, crc.value)
                eof = true
                return false
            }
            val budget = archive.session.budget
            if (budget.lock.tryLock()) {
                try {
                    budget.chargeOutput(n)
                } finally {
                    budget.lock.unlock()
                }
            } else {
                runBlocking { budget.lock.withLock { budget.chargeOutput(n) } }
            }
            require(n <= entry.size - delivered) { "ZIP entry exceeds declared size" }
            crc.update(output, 0, n)
            delivered += n
            position = 0
            limit = n
            return true
        } catch (e: Exception) {
            release()
            closed = true
            val cause = if (e is IllegalStateException || e is ApkException) e else ApkException(e.asIssue(), e)
            throw IOException(cause.message, cause).also { failure = it }
        }
    }

    private fun checkReadable() {
        failure?.let { throw it }
        if (closed) throw IOException("Entry reader closed")
        try {
            archive.checkOpen()
        } catch (e: IllegalStateException) {
            release()
            throw IOException(e.message, e)
        }
    }

    override fun read(): Int {
        checkReadable()
        return if (fill()) output[position++].toInt() and 255 else -1
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (off < 0 || len < 0 || off > b.size - len) throw IndexOutOfBoundsException()
        checkReadable()
        if (len == 0) return 0
        if (!fill()) return -1
        val n = minOf(len, limit - position)
        output.copyInto(b, off, position, position + n)
        position += n
        return n
    }

    override fun available(): Int {
        checkReadable()
        return limit - position
    }

    private fun release() {
        cursor?.close()
        cursor = null
    }

    override fun close() {
        closed = true
        release()
    }
}
