package io.github.libchecker.kapk

import io.github.libchecker.kapk.binary.binaryInput
import io.github.libchecker.kapk.binary.dexInput
import io.github.libchecker.kapk.binary.prefix
import io.github.libchecker.kapk.dex.DexReader
import io.github.libchecker.kapk.io.BudgetExceeded
import io.github.libchecker.kapk.io.Limit
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

data class DexHeader(
    val version: Int,
    val headerOffset: Long,
    val fileSize: Long,
    val strings: Int,
    val types: Int,
    val prototypes: Int,
    val fields: Int,
    val methods: Int,
    val classes: Int,
)

data class DexFile(val path: String, val header: DexHeader, val splitName: String? = null)

data class DexMethod(
    val owner: String,
    val name: String,
    val parameters: List<String>,
    val returnType: String,
)

data class DexField(val owner: String, val name: String, val type: String)

data class DexQuery(
    val classes: Boolean = true,
    val types: Boolean = false,
    val methods: Boolean = false,
    val fields: Boolean = false,
    val strings: Boolean = false,
    val maxRecords: Int = 500_000,
    val maxStringChars: Int = 8 * 1024 * 1024,
) {
    init {
        require(maxRecords >= 0 && maxStringChars >= 0)
    }
}

data class DexIndex(
    val header: DexHeader,
    val classes: List<String>?,
    val types: List<String>?,
    val methods: List<DexMethod>?,
    val fields: List<DexField>?,
    val strings: List<String>?,
)

object Dex {
    suspend fun read(bytes: ByteArray, query: DexQuery = DexQuery(), headerOffset: Long = 0): ParseResult<DexIndex> =
        parse { DexReader(bytes.binaryInput(), bytes.size.toLong()).index(headerOffset, query) }
}

internal val rootDexPrefixes = listOf("classes".encodeToByteArray())
internal val dexPath = Regex("classes(?:[2-9]|[1-9][0-9]+)?\\.dex")

// An existing index has decoded names already. Avoid a regex match on every unrelated entry.
internal fun String.isRootDex(): Boolean = startsWith("classes") && dexPath.matches(this)

/** Header-only scan in central directory order. DEX 041 can contain multiple logical dex files. */
@Throws(Exception::class)
suspend fun ApkArchive.dexFiles(): ParseResult<List<DexFile>> = dexFiles(null)

/** Probe a physical entry selected from this archive, regardless of its name. */
@Throws(Exception::class)
suspend fun ApkArchive.dexFiles(entry: ApkEntry): ParseResult<List<DexFile>> = dexFiles(null, entry)

internal suspend fun ApkArchive.dexFiles(
    candidates: List<ApkEntry>?,
    selected: ApkEntry? = null,
): ParseResult<List<DexFile>> = parse { issues ->
    val entries = if (selected != null) selectedDex(selected)
    else matchingEntries(candidates, rootDexPrefixes) { it.name?.isRootDex() == true }
    val files = mutableListOf<DexFile>()
    val headers = zip.headers(entries, options.maxBufferBytes, probePayload = true)
    for ((index, entry) in entries.withIndex()) {
        currentCoroutineContext().ensureActive()
        try {
            val path = requireNotNull(entry.name)
            val first = DexReader(prefix(entry, 120, headers?.next(index)).binaryInput(), entry.size).header(0)
            files.add(DexFile(path, first))
            if (first.fileSize == entry.size) continue
            val reader = DexReader(dexInput(entry), entry.size)
            var offset = first.fileSize
            while (offset < entry.size) {
                if (files.size >= options.maxEntries) throw BudgetExceeded(Limit.ENTRIES)
                val header = reader.header(offset)
                files.add(DexFile(path, header))
                offset += header.fileSize
            }
        } catch (e: Exception) {
            val issue = e.asIssue()
            issues.add(issue.copy(message = "${entry.name}: ${issue.message}"))
            if (issue.kind == IssueKind.BUDGET || issues.size >= 1024) break
        }
    }
    files
}

@Throws(Exception::class)
suspend fun ApkArchive.dexIndex(
    path: String = "classes.dex",
    query: DexQuery = DexQuery(),
    headerOffset: Long = 0,
): ParseResult<DexIndex> = parse {
    val entry = requireEntry(path)
    DexReader(dexInput(entry), entry.size).index(headerOffset, query)
}

@Throws(Exception::class)
suspend fun ApkSet.dexFiles(): ParseResult<List<DexFile>> = parse { issues ->
    buildList {
        for (member in members) {
            val name = member.identity.splitName
            val files = member.archive.dexFiles().collect(name, issues).orEmpty()
            for (file in files) add(file.copy(splitName = name))
        }
    }
}
