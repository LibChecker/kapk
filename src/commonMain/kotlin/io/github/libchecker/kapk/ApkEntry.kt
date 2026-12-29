package io.github.libchecker.kapk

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

    internal fun matches(bytes: ByteArray): Boolean {
        if (originalName != null) return originalName.contentEquals(bytes)
        val ascii = checkNotNull(name)
        return ascii.length == bytes.size && bytes.indices.all { bytes[it].toInt() == ascii[it].code }
    }
}

internal suspend fun ApkArchive.matchingEntries(
    candidates: List<ApkEntry>? = null,
    prefixes: List<ByteArray>? = null,
    test: (ApkEntry) -> Boolean,
): List<ApkEntry> {
    checkOpen()
    if (candidates == null && options.selective) return zip.select(prefixes, test)
    val context = currentCoroutineContext()
    return (candidates ?: zip.index().entries).filter { entry ->
        context.ensureActive()
        test(entry)
    }
}
