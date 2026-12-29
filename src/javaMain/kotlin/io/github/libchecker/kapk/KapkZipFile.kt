package io.github.libchecker.kapk

import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.charset.Charset
import java.util.Collections
import java.util.Enumeration
import java.util.zip.ZipEntry
import kotlinx.coroutines.runBlocking

/**
 * Blocking ZIP reader for JVM and Android. Named lookup selects the first directory record.
 * Use the original enumerated entry to distinguish duplicates. Finish streams before close.
 */
class KapkZipFile @Throws(IOException::class) constructor(
    file: File,
    fallback: Charset = Charsets.UTF_8,
    options: ApkOptions = Apk.defaultOptions,
) : Closeable {
    private class Entry(val original: ApkEntry, name: String) : ZipEntry(name) {
        init {
            size = original.size
            compressedSize = original.compressedSize
            crc = original.crc32
            if (original.isStored || original.isDeflated) method = original.method
        }
    }

    private val archive = blocking { Apk.open(file, options) }
    private val directory: List<Entry>
    private val first = HashMap<String, Entry>()

    init {
        try {
            directory = blocking { archive.entries().getOrThrow() }.map { original ->
                val entry = Entry(original, original.nameOrDecode(fallback))
                first.putIfAbsent(entry.name, entry)
                entry
            }
        } catch (failure: Throwable) {
            archive.close()
            throw failure
        }
    }

    fun entries(): Enumeration<out ZipEntry> {
        archive.checkOpen()
        return Collections.enumeration(directory)
    }

    fun getEntry(name: String): ZipEntry? {
        archive.checkOpen()
        return first[name]
    }

    private fun resolve(entry: ZipEntry): ApkEntry {
        archive.checkOpen()
        val selected = entry as? Entry ?: first[entry.name] ?: throw IllegalArgumentException("Unknown ZIP entry")
        archive.zip.requireOwned(selected.original)
        return selected.original
    }

    fun getInputStream(entry: ZipEntry): InputStream = archive.openInputStream(resolve(entry))

    @Throws(IOException::class)
    fun dataOffset(entry: ZipEntry): Long = blocking { archive.dataOffset(resolve(entry)).getOrThrow() }

    override fun close() = archive.close()

    private fun <T> blocking(block: suspend () -> T): T = try {
        runBlocking { block() }
    } catch (failure: ApkException) {
        throw IOException(failure.message, failure)
    }
}
