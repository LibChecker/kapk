package io.github.libchecker.kapk

import io.github.libchecker.kapk.binary.DexPageInput
import io.github.libchecker.kapk.dex.DescriptorBlock
import io.github.libchecker.kapk.dex.DescriptorStream
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

data class DexClassesVisited(val entries: Int, val classes: Int, val stopped: Boolean)

/**
 * Visit class descriptors without materializing the whole DEX. Stored entries use pages.
 * Deflated entries use forward-only reads in descriptor byte order, retaining class ordinals.
 */
@Throws(Exception::class)
suspend fun ApkArchive.visitDexClasses(
    scope: DexEntryScope = DexEntryScope.ROOT,
    limits: DexLimits = DexLimits(),
    maxTableBytes: Int = 16 * 1024 * 1024,
    visit: (DexFile, Int, String) -> DexFileVisit,
): ParseResult<DexClassesVisited> = visitClasses(scope, null, limits, maxTableBytes, visit)

/** Stream one explicit entry by ordinal without looking up its name or buffering its entire contents. */
@Throws(Exception::class)
suspend fun ApkArchive.visitDexClasses(
    entry: ApkEntry,
    limits: DexLimits = DexLimits(),
    maxTableBytes: Int = 16 * 1024 * 1024,
    visit: (DexFile, Int, String) -> DexFileVisit,
): ParseResult<DexClassesVisited> = visitClasses(DexEntryScope.ROOT, entry, limits, maxTableBytes, visit)

private suspend fun ApkArchive.visitClasses(
    scope: DexEntryScope,
    selected: ApkEntry?,
    limits: DexLimits,
    maxTableBytes: Int,
    visit: (DexFile, Int, String) -> DexFileVisit,
): ParseResult<DexClassesVisited> {
    require(maxTableBytes >= 0)
    val entries = try {
        if (selected != null) selectedDex(selected) else dexEntries(scope)
    } catch (e: Exception) {
        return ParseResult.Failure(e.asIssue())
    }
    var visited = 0
    var classes = 0
    var stopped = false
    val issues = mutableListOf<ParseIssue>()
    val emit = { file: DexFile, ordinal: Int, descriptor: String ->
        classes++
        visit(file, ordinal, descriptor)
    }
    val inflater by lazy(LazyThreadSafetyMode.NONE) { session.root.blockInflater() }
    val first by lazy(LazyThreadSafetyMode.NONE) { ByteArray(8192) }
    val bulk by lazy(LazyThreadSafetyMode.NONE) { ByteArray(64 * 1024) }
    for (entry in entries) {
        currentCoroutineContext().ensureActive()
        try {
            val path = requireNotNull(entry.name)
            visited++
            val blocks = if (entry.isDeflated) inflater else null
            val complete = when {
                entry.isStored -> storedClasses(entry, limits, emit)
                blocks == null -> forwardClasses(entry, limits, maxTableBytes, emit)
                else -> zip.readBlocks(entry, blocks, bulk) { input ->
                    val reader = DescriptorStream(entry.size, limits, maxTableBytes) {
                        // Limit read-ahead for early hits. The cursor consumes a block before requesting another.
                        val bytes = if (classes < 64) first else bulk
                        DescriptorBlock(bytes, input.read(bytes))
                    }
                    reader.visit(path, emit)
                }
            }
            currentCoroutineContext().ensureActive()
            if (!complete) {
                stopped = true
                break
            }
        } catch (e: UserCallbackFailure) {
            throw e.original
        } catch (e: Exception) {
            val issue = e.asIssue()
            issues += issue.copy(message = "${entry.name}: ${issue.message}")
            if (issues.size >= 1024) break
        }
    }
    val result = DexClassesVisited(visited, classes, stopped)
    return if (issues.isEmpty()) ParseResult.Complete(result) else ParseResult.Partial(result, issues)
}

private suspend fun ApkArchive.storedClasses(
    entry: ApkEntry,
    limits: DexLimits,
    emit: (DexFile, Int, String) -> DexFileVisit,
): Boolean {
    val path = requireNotNull(entry.name)
    val input = DexPageInput(zip.storedSource(entry))
    var start = 0L
    var files = 0
    do {
        require(++files <= options.maxEntries)
        input.dexView(entry.size, start, limits, this).use { view ->
            val dex = view.access()
            val file = DexFile(path, view.header)
            dex.charge(view.header.classes)
            val context = currentCoroutineContext()
            repeat(view.header.classes) { index ->
                context.ensureActive()
                val descriptor = dex.descriptor(input, index)
                if (userCallback { emit(file, index, descriptor) } == DexFileVisit.STOP) return false
            }
            start += view.header.fileSize
        }
    } while (start < entry.size)
    return true
}

private suspend fun ApkArchive.forwardClasses(
    entry: ApkEntry,
    limits: DexLimits,
    maxTableBytes: Int,
    emit: (DexFile, Int, String) -> DexFileVisit,
): Boolean = coroutineScope {
    val chunks = Channel<ByteArray>(capacity = 1)
    val producer = launch {
        try {
            zip.readTo(entry) { chunks.send(it) }
            chunks.close()
        } catch (error: Throwable) {
            chunks.close(error)
        }
    }
    try {
        val reader = DescriptorStream(entry.size, limits, maxTableBytes) {
            val chunk = chunks.receiveCatching()
            chunk.exceptionOrNull()?.let { throw it }
            DescriptorBlock(requireNotNull(chunk.getOrNull()) { "Truncated DEX stream" })
        }
        val complete = reader.visit(requireNotNull(entry.name), emit)
        if (complete) {
            // Drain through CRC validation. A requested early exit cancels the inflater instead.
            for (chunk in chunks) currentCoroutineContext().ensureActive()
        }
        complete
    } finally {
        producer.cancel()
        chunks.cancel()
    }
}
