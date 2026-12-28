package io.github.libchecker.kapk

import io.github.libchecker.kapk.zip.ZipEntry
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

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

internal fun ZipEntry.libraryPath(): String? {
    val path = name ?: return null
    if (!path.startsWith("lib/") || !path.endsWith(".so")) return null
    val abiEnd = path.indexOf('/', 4)
    if (abiEnd <= 4 || abiEnd >= path.length - 4 || path.indexOf('/', abiEnd + 1) != -1) return null
    val abi = path.substring(4, abiEnd)
    return path.takeUnless { abi == "." || abi == ".." || '\\' in it || '\u0000' in it }
}

internal suspend fun ApkArchive.matchingEntries(test: (ZipEntry) -> Boolean): List<ZipEntry> {
    checkOpen()
    if (options.selective) return zip.select(test)
    val context = currentCoroutineContext()
    return zip.index().entries.filter { entry ->
        context.ensureActive()
        test(entry)
    }
}

@Throws(Exception::class)
suspend fun ApkArchive.nativeLibraries(): ParseResult<List<NativeLibrary>> = parse { issues ->
    val libraries = mutableListOf<NativeLibrary>()
    for (entry in matchingEntries { it.libraryPath() != null }) {
        val path = requireNotNull(entry.name)
        try {
            val offset = zip.dataOffset(entry)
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
