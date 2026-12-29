package io.github.libchecker.kapk

import java.io.IOException
import java.io.InputStream
import java.nio.charset.Charset
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

/** Decode only otherwise undecodable names. Unicode extra fields and valid UTF-8 take precedence. */
fun ApkEntry.nameOrDecode(fallback: Charset): String = nameOrElse { String(it, fallback) }

/** Blocking, single-consumer stream. Close it before closing the archive. Read through EOF to verify CRC. */
fun ApkArchive.openInputStream(entry: ApkEntry): InputStream {
    checkOpen()
    zip.requireOwned(entry)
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
