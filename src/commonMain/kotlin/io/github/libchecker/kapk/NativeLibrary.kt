package io.github.libchecker.kapk

import io.github.libchecker.kapk.zip.AmbiguousEntry

/** STANDARD selects direct .so children of each ABI directory. ASSETS is recursive. ALL accepts any .so path. */
enum class NativeLibraryScope { STANDARD, ASSETS, ALL }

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
private val assetPrefixes = listOf("assets/".encodeToByteArray())
private val librarySuffix = ".so".encodeToByteArray()

/**
 * Select SO records without opening their local headers. [abi] applies only to STANDARD.
 * [strictNames] rejects undecodable names, aliases to or from .so and duplicate selected paths.
 */
@Throws(Exception::class)
suspend fun ApkArchive.nativeLibraryEntries(
    scope: NativeLibraryScope = NativeLibraryScope.STANDARD,
    abi: String? = null,
    strictNames: Boolean = false,
): ParseResult<List<ApkEntry>> = parse {
    if (abi != null) {
        require(scope == NativeLibraryScope.STANDARD && abi.isNotEmpty() && abi != "." && abi != ".." &&
            abi.none { it == '/' || it == '\\' || it == '\u0000' }) { "Expected a single ABI in STANDARD scope" }
    }
    val abiPrefix = abi?.let { "lib/$it/" }
    val names = if (strictNames) mutableSetOf<String>() else null
    val prefixes = when {
        strictNames -> null
        scope == NativeLibraryScope.STANDARD -> libraryPrefixes
        scope == NativeLibraryScope.ASSETS -> assetPrefixes
        else -> null
    }
    matchingEntries(prefixes = prefixes, suffix = if (strictNames) null else librarySuffix) { entry ->
        val path = entry.name
        if (names != null) {
            requireNotNull(path) { "Undecodable ZIP name at index ${entry.ordinal}" }
            if (entry.renamedAcrossAsciiSuffix(".so")) {
                throw ApkException(ParseIssue(IssueKind.AMBIGUOUS, "Renamed library at index ${entry.ordinal}"))
            }
        }
        if (path == null) return@matchingEntries false
        val selected = when (scope) {
            NativeLibraryScope.STANDARD -> (abiPrefix == null || path.startsWith(abiPrefix)) && entry.libraryPath() != null
            NativeLibraryScope.ASSETS -> path.startsWith("assets/") && path.endsWith(".so")
            NativeLibraryScope.ALL -> path.endsWith(".so")
        }
        if (selected && names != null && !names.add(path)) throw AmbiguousEntry(path)
        selected
    }
}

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
