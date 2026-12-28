package io.github.libchecker.kapk

import io.github.libchecker.kapk.binary.DexPageInput
import io.github.libchecker.kapk.binary.checkedInt
import io.github.libchecker.kapk.dex.DescriptorStream
import io.github.libchecker.kapk.zip.ZipEntry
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
): ParseResult<DexClassesVisited> {
    require(maxTableBytes >= 0)
    val entries = try {
        dexEntries(scope)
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
    for (entry in entries) {
        currentCoroutineContext().ensureActive()
        try {
            val path = requireNotNull(entry.name)
            visited++
            val complete = if (entry.method == 0) {
                storedClasses(entry, limits, emit)
            } else {
                forwardClasses(entry, limits, maxTableBytes, emit)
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
    entry: ZipEntry,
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
            repeat(view.header.classes) { index ->
                val descriptor = dex.type(dex.classDef(index).readU32Le().checkedInt())
                if (userCallback { emit(file, index, descriptor) } == DexFileVisit.STOP) return false
            }
            start += view.header.fileSize
        }
    } while (start < entry.size)
    return true
}

private suspend fun ApkArchive.forwardClasses(
    entry: ZipEntry,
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
        val reader = DescriptorStream(chunks, entry.size, limits, maxTableBytes)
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
