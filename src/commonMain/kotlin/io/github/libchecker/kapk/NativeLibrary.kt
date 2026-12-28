package io.github.libchecker.kapk

data class NativeLibrary(
    val path: String,
    val abi: String,
    val name: String,
    val size: Long,
    val compressedSize: Long,
    val compressionMethod: Int,
    val dataOffset: Long,
    val splitName: String? = null,
) {
    /** Only a stored library can be mapped directly from this ZIP entry. */
    val zipAligned16KiB: Boolean? get() = if (compressionMethod == 0) dataOffset % 16384 == 0L else null
}

internal val libraryPrefixes = listOf("lib/".encodeToByteArray())

internal fun ApkEntry.libraryPath(): String? {
    val path = name ?: return null
    if (!path.startsWith("lib/") || !path.endsWith(".so")) return null
    val abiEnd = path.indexOf('/', 4)
    if (abiEnd <= 4 || abiEnd >= path.length - 4 || path.indexOf('/', abiEnd + 1) != -1) return null
    val abi = path.substring(4, abiEnd)
    return path.takeUnless { abi == "." || abi == ".." || '\\' in it || '\u0000' in it }
}

@Throws(Exception::class)
suspend fun ApkArchive.nativeLibraries(): ParseResult<List<NativeLibrary>> = nativeLibraries(null)

internal suspend fun ApkArchive.nativeLibraries(candidates: List<ApkEntry>?): ParseResult<List<NativeLibrary>> = parse { issues ->
    val libraries = mutableListOf<NativeLibrary>()
    val entries = matchingEntries(candidates, libraryPrefixes) { it.libraryPath() != null }
    val headers = zip.headers(entries, options.maxBufferBytes)
    for ((index, entry) in entries.withIndex()) {
        val path = requireNotNull(entry.name)
        try {
            val offset = zip.dataOffset(entry, headers?.next(index))
            libraries.add(
                NativeLibrary(
                    path, path.substring(4, path.lastIndexOf('/')), path.substringAfterLast('/'),
                    entry.size, entry.compressedSize, entry.method, offset,
                ),
            )
        } catch (e: Exception) {
            val issue = e.asIssue()
            issues += issue.copy(message = "$path: ${issue.message}")
            if (issue.kind == IssueKind.BUDGET || issues.size >= 1024) break
        }
    }
    libraries
}
