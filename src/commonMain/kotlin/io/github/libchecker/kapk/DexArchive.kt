package io.github.libchecker.kapk

import io.github.libchecker.kapk.binary.BinaryInput
import io.github.libchecker.kapk.binary.DexBuffer
import io.github.libchecker.kapk.io.BudgetExceeded
import io.github.libchecker.kapk.io.InflateWorkspace
import io.github.libchecker.kapk.io.Limit
import io.github.libchecker.kapk.io.MAX_PACKED
import io.github.libchecker.kapk.zip.AmbiguousEntry
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

enum class DexEntryScope { ROOT, INCLUDING_NESTED }
enum class DexFileVisit { CONTINUE, STOP }

data class DexFilesVisited(val entries: Int, val logicalFiles: Int, val stopped: Boolean)

data class DexEntryResult(val file: DexFile, val result: DexScanResult)

data class DexArchiveResult(
    val files: List<DexEntryResult>,
    val visited: DexFilesVisited,
) {
    val matchedGroups: Set<String> get() = files.flatMapTo(mutableSetOf()) { it.result.matches.keys }
}

private val nestedDexPath = Regex("classes[0-9]*\\.dex")

internal fun ApkArchive.selectedDex(entry: ApkEntry): List<ApkEntry> {
    checkOpen()
    zip.requireOwned(entry)
    require(entry.name != null && !entry.isDirectory) { "Expected a named DEX entry" }
    return listOf(entry)
}

internal suspend fun ApkArchive.dexEntries(scope: DexEntryScope): List<ApkEntry> {
    val names = mutableSetOf<String>()
    val prefixes = if (scope == DexEntryScope.ROOT) rootDexPrefixes else null
    return matchingEntries(prefixes = prefixes) { entry ->
        val name = entry.name ?: return@matchingEntries false
        val selected = when (scope) {
            DexEntryScope.ROOT -> name.isRootDex()
            DexEntryScope.INCLUDING_NESTED -> nestedDexPath.matches(name.substringAfterLast('/'))
        }
        // Check before reporting an early hit, even if the duplicate occurs much later.
        if (selected && !names.add(name)) throw AmbiguousEntry(name)
        selected
    }
}

/** Opens a physical entry only once, even for a DEX 041 container. Each callback borrows one view. */
@Throws(Exception::class)
suspend fun ApkArchive.visitDexFiles(
    scope: DexEntryScope = DexEntryScope.ROOT,
    limits: DexLimits = DexLimits(),
    visit: suspend (DexFile, DexView) -> DexFileVisit,
): ParseResult<DexFilesVisited> = visitFiles(scope, limits, null, false, null, visit)

/** Read one caller-selected physical entry, including every logical header in a DEX 041 container. */
@Throws(Exception::class)
suspend fun ApkArchive.visitDexFiles(
    entry: ApkEntry,
    limits: DexLimits = DexLimits(),
    visit: suspend (DexFile, DexView) -> DexFileVisit,
): ParseResult<DexFilesVisited> = visitFiles(DexEntryScope.ROOT, limits, null, false, null, visit, entry)

/** Provided only by opt-in platform readers. Consume results strictly in directory order. */
internal interface DexReadAhead : AutoCloseable {
    suspend fun read(index: Int): BinaryInput
}

internal typealias DexReadAheadFactory = suspend (ApkArchive, List<ApkEntry>, Int) -> DexReadAhead?

private suspend fun ApkArchive.visitFiles(
    scope: DexEntryScope,
    limits: DexLimits,
    split: String?,
    exhaustive: Boolean,
    prefetch: DexReadAheadFactory?,
    visit: suspend (DexFile, DexView) -> DexFileVisit,
    selected: ApkEntry? = null,
    dense: Boolean = false,
): ParseResult<DexFilesVisited> {
    val entries = try {
        if (selected != null) selectedDex(selected) else dexEntries(scope)
    } catch (e: Exception) {
        return ParseResult.Failure(e.asIssue())
    }
    val context = currentCoroutineContext()
    // Only queries that require every DEX pre-size the workspace.
    var capacity = 0
    var packed = 0
    if (exhaustive) for (entry in entries) {
        context.ensureActive()
        if (entry.isDeflated && entry.size <= options.maxBufferBytes) {
            capacity = maxOf(capacity, entry.size.toInt())
            if (entry.compressedSize in 1..MAX_PACKED.toLong()) {
                packed = maxOf(packed, entry.compressedSize.toInt())
            }
        }
    }
    val queue = if (exhaustive) prefetch?.invoke(this, entries, capacity) else null
    val workspace = if (queue == null) InflateWorkspace(packed) else null
    val buffer = DexBuffer(this, capacity, workspace)
    val issues = mutableListOf<ParseIssue>()
    var logical = 0
    var physical = 0
    var stopped = false
    try {
        outer@ for ((index, entry) in entries.withIndex()) {
            context.ensureActive()
            val path = requireNotNull(entry.name)
            try {
                physical++
                val input = queue?.read(index) ?: buffer.read(entry, dense)
                var offset = 0L
                do {
                    if (logical >= options.maxEntries) throw BudgetExceeded(Limit.ENTRIES)
                    input.dexView(entry.size, offset, limits, this).use { view ->
                        logical++
                        val file = DexFile(path, view.header, split)
                        stopped = userCallback { visit(file, view) } == DexFileVisit.STOP
                        offset += view.header.fileSize
                    }
                    context.ensureActive()
                    if (stopped) break@outer
                } while (offset < entry.size)
            } catch (failure: UserCallbackFailure) {
                throw failure.original
            } catch (e: Exception) {
                issues += e.asIssue().inFile(null, path)
                if (issues.size >= 1024) break
            }
        }
    } finally {
        workspace?.close()
        queue?.close()
    }
    val summary = DexFilesVisited(physical, logical, stopped)
    return if (issues.isEmpty()) ParseResult.Complete(summary) else ParseResult.Partial(summary, issues)
}

private fun ParseIssue.inFile(split: String?, path: String) =
    copy(message = if (split == null) "$path: $message" else "$split/$path: $message")

/** Evaluates pending groups in one pass per DEX. Annotations and pool projections span all files. */
@Throws(Exception::class)
suspend fun ApkArchive.scanDex(
    query: DexScanQuery,
    scope: DexEntryScope = DexEntryScope.ROOT,
    limits: DexLimits = DexLimits(),
): ParseResult<DexArchiveResult> = scanArchives(listOf(null to this), query, scope, limits)

@Throws(Exception::class)
suspend fun ApkSet.scanDex(
    query: DexScanQuery,
    scope: DexEntryScope = DexEntryScope.ROOT,
    limits: DexLimits = DexLimits(),
): ParseResult<DexArchiveResult> =
    scanArchives(members.map { it.identity.splitName to it.archive }, query, scope, limits)

internal suspend fun scanArchives(
    archives: List<Pair<String?, ApkArchive>>,
    query: DexScanQuery,
    scope: DexEntryScope,
    limits: DexLimits,
    prefetch: DexReadAheadFactory? = null,
): ParseResult<DexArchiveResult> = parse { issues ->
    val pending = query.groups.toMutableMap()
    val remainingStrings = query.poolStrings.toMutableSet()
    val results = mutableListOf<DexEntryResult>()
    var entries = 0
    var logical = 0
    var stopped = false
    val exhaustive = query.annotations != null || query.stringPrefixes.isNotEmpty()
    val dense = query.annotations?.let { it.sites.isNotEmpty() && it.types?.isEmpty() != true } == true
    for ((split, archive) in archives) {
        val visited = archive.visitFiles(scope, limits, split, exhaustive, prefetch, dense = dense, visit = { file, view ->
            val projected = query.copy(groups = pending, poolStrings = remainingStrings)
            val result = view.scan(projected)
            val value = when (result) {
                is ParseResult.Complete -> result.value
                is ParseResult.Partial -> {
                    issues += result.issues.map { it.inFile(split, file.path) }
                    result.value
                }
                is ParseResult.Failure -> {
                    issues += result.issue.inFile(split, file.path)
                    null
                }
            }
            if (value != null) {
                results += DexEntryResult(file, value)
                for (key in value.matches.keys) pending.remove(key)
                for (string in value.strings) remainingStrings.remove(string)
            }
            val done = pending.isEmpty() && remainingStrings.isEmpty() && !exhaustive
            if (done || issues.size >= 1024) DexFileVisit.STOP else DexFileVisit.CONTINUE
        })
        val summary = visited.collect(split, issues)
        if (summary != null) {
            entries += summary.entries
            logical += summary.logicalFiles
            stopped = summary.stopped
        }
        if (stopped || issues.size >= 1024) break
    }
    DexArchiveResult(results, DexFilesVisited(entries, logical, stopped))
}
