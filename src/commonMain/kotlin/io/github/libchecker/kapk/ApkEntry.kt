package io.github.libchecker.kapk

import io.github.libchecker.kapk.binary.prefix
import io.github.libchecker.kapk.io.BudgetExceeded
import io.github.libchecker.kapk.io.Limit
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** A null name means the original bytes could not be decoded reliably. */
class ApkEntry internal constructor(
    internal val owner: Any,
    val ordinal: Int,
    val name: String?,
    // Reconstruct only ordinary ASCII names. Retain undecodable or overridden bytes exactly.
    private val originalName: ByteArray?,
    val flags: Int,
    val method: Int,
    val crc32: Long,
    val compressedSize: Long,
    val size: Long,
    val localHeaderOffset: Long,
    internal val wideDescriptor: Boolean,
) {
    internal val rawLength get() = originalName?.size ?: checkNotNull(name).length
    val isStored: Boolean get() = method == 0
    val isDeflated: Boolean get() = method == 8
    val isDirectory: Boolean get() = name?.endsWith('/') == true

    /** Returns a defensive copy of the central directory name. */
    fun rawName(): ByteArray = originalName?.copyOf() ?: checkNotNull(name).encodeToByteArray()

    /** An explicit fallback for display or compatibility. Never changes lookup or entry identity. */
    fun nameOrElse(decode: (ByteArray) -> String): String = name ?: decode(rawName())

    /** A Unicode path field can both introduce and hide a suffix. */
    internal fun renamedAcrossAsciiSuffix(suffix: String): Boolean {
        val raw = originalName ?: return false
        val path = name ?: return false
        if (flags and 0x800 != 0) return false
        val start = raw.size - suffix.length
        val rawMatch = start >= 0 && suffix.indices.all { raw[start + it].toInt() == suffix[it].code }
        return (rawMatch || path.endsWith(suffix)) && !raw.contentEquals(path.encodeToByteArray())
    }

    internal fun matches(bytes: ByteArray): Boolean {
        if (originalName != null) return originalName.contentEquals(bytes)
        val ascii = checkNotNull(name)
        return ascii.length == bytes.size && bytes.indices.all { bytes[it].toInt() == ascii[it].code }
    }
}

/** Match decoded ZIP paths literally, including directory entries and duplicate names. */
@Throws(Exception::class)
suspend fun ApkArchive.entriesWithPrefix(prefix: String): ParseResult<List<ApkEntry>> = parse {
    val prefixes = prefix.asciiFilter(options.selective)?.let { listOf(it) }
    matchingEntries(prefixes = prefixes) { it.name?.startsWith(prefix) == true }
}

/** Match a case-sensitive suffix, optionally within a literal path prefix. */
@Throws(Exception::class)
suspend fun ApkArchive.entriesWithSuffix(suffix: String, prefix: String = ""): ParseResult<List<ApkEntry>> {
    if (prefix.isEmpty() && !options.selective) return findEntries { it.name?.endsWith(suffix) == true }
    return parse {
        val prefixes = prefix.asciiFilter(options.selective)?.let { listOf(it) }
        matchingEntries(prefixes = prefixes, suffix = suffix.asciiFilter(options.selective)) { entry ->
            val path = entry.name ?: return@matchingEntries false
            path.endsWith(suffix) && (prefix.isEmpty() || path.startsWith(prefix))
        }
    }
}

// Only prefilter when a comparison on raw bytes cannot discard a decoded match.
// A string prefix may even end between the two UTF-16 code units of a supplementary character.
private fun String.asciiFilter(selective: Boolean): ByteArray? =
    if (selective && length in 1..65535 && all { it.code < 128 }) encodeToByteArray() else null

/** Read exactly [length] bytes. A prefix alone does not establish the entry's CRC. */
@Throws(Exception::class)
suspend fun ApkArchive.readEntryPrefix(name: String, length: Int): ParseResult<ByteArray> =
    parse { readPrefix(requireEntry(name), length) }

/** Use a specific record from this archive, including a duplicate selected by ordinal. */
@Throws(Exception::class)
suspend fun ApkArchive.readEntryPrefix(entry: ApkEntry, length: Int): ParseResult<ByteArray> =
    parse { readPrefix(entry, length) }

private suspend fun ApkArchive.readPrefix(entry: ApkEntry, length: Int): ByteArray {
    checkOpen()
    currentCoroutineContext().ensureActive()
    zip.requireOwned(entry)
    require(length >= 0 && length <= entry.size) { "Prefix length outside entry" }
    if (length > options.maxBufferBytes) throw BudgetExceeded(Limit.WINDOW)
    return if (length == 0) byteArrayOf() else prefix(entry, length)
}

/**
 * Resolve offsets in request order. Keys are the supplied entry objects so duplicate
 * paths remain distinct. A failed header check never returns an incomplete map.
 */
@Throws(Exception::class)
suspend fun ApkArchive.dataOffsets(entries: List<ApkEntry>): ParseResult<Map<ApkEntry, Long>> = parse {
    checkOpen()
    val context = currentCoroutineContext()
    context.ensureActive()
    // Validate ownership before a range source can prefetch any local headers.
    for (entry in entries) {
        context.ensureActive()
        zip.requireOwned(entry)
    }
    val headers = zip.headers(entries, options.maxBufferBytes)
    val offsets = linkedMapOf<ApkEntry, Long>()
    for ((index, entry) in entries.withIndex()) {
        context.ensureActive()
        offsets[entry] = zip.dataOffset(entry, headers?.next(index))
    }
    offsets
}

internal suspend fun ApkArchive.matchingEntries(
    candidates: List<ApkEntry>? = null,
    prefixes: List<ByteArray>? = null,
    suffix: ByteArray? = null,
    test: (ApkEntry) -> Boolean,
): List<ApkEntry> {
    checkOpen()
    if (candidates == null && options.selective) return zip.select(prefixes, suffix, test)
    val context = currentCoroutineContext()
    return (candidates ?: zip.index().entries).filter { entry ->
        context.ensureActive()
        test(entry)
    }
}
