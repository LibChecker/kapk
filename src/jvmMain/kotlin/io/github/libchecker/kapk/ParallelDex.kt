package io.github.libchecker.kapk

import io.github.libchecker.kapk.binary.BinaryInput
import io.github.libchecker.kapk.binary.DexBuffer
import io.github.libchecker.kapk.io.INFLATE_BLOCK
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.withLock

private const val DEFAULT_PARALLEL_BYTES = 64 * 1024 * 1024

/**
 * Desktop JVM only. Overlap up to two mandatory DEFLATE reads while keeping scans ordered.
 * [maxParallelBufferBytes] gates read-ahead buffers. Serial fallback uses [ApkOptions.maxBufferBytes].
 */
@Throws(Exception::class)
suspend fun ApkArchive.scanDexParallel(
    query: DexScanQuery,
    scope: DexEntryScope = DexEntryScope.ROOT,
    limits: DexLimits = DexLimits(),
    maxParallelBufferBytes: Int = DEFAULT_PARALLEL_BYTES,
): ParseResult<DexArchiveResult> = parallelScan(listOf(null to this), query, scope, limits, maxParallelBufferBytes)

/** Members are still visited one at a time. Each member has its own read-ahead eligibility check. */
@Throws(Exception::class)
suspend fun ApkSet.scanDexParallel(
    query: DexScanQuery,
    scope: DexEntryScope = DexEntryScope.ROOT,
    limits: DexLimits = DexLimits(),
    maxParallelBufferBytes: Int = DEFAULT_PARALLEL_BYTES,
): ParseResult<DexArchiveResult> =
    parallelScan(members.map { it.identity.splitName to it.archive }, query, scope, limits, maxParallelBufferBytes)

suspend fun ApkArchive.scanDexParallel(
    scope: DexEntryScope = DexEntryScope.ROOT,
    limits: DexLimits = DexLimits(),
    maxParallelBufferBytes: Int = DEFAULT_PARALLEL_BYTES,
    configure: DexScanBuilder.() -> Unit,
): ParseResult<DexArchiveResult> = scanDexParallel(dexScanQuery(configure), scope, limits, maxParallelBufferBytes)

suspend fun ApkSet.scanDexParallel(
    scope: DexEntryScope = DexEntryScope.ROOT,
    limits: DexLimits = DexLimits(),
    maxParallelBufferBytes: Int = DEFAULT_PARALLEL_BYTES,
    configure: DexScanBuilder.() -> Unit,
): ParseResult<DexArchiveResult> = scanDexParallel(dexScanQuery(configure), scope, limits, maxParallelBufferBytes)

private suspend fun parallelScan(
    archives: List<Pair<String?, ApkArchive>>,
    query: DexScanQuery,
    scope: DexEntryScope,
    limits: DexLimits,
    maxBytes: Int,
): ParseResult<DexArchiveResult> = coroutineScope {
    require(maxBytes >= 0)
    scanArchives(archives, query, scope, limits) { archive, entries, capacity ->
        if (archive.canPrefetch(entries, capacity, maxBytes)) {
            OrderedInflation(this, archive, entries, capacity)
        } else null
    }
}

internal suspend fun ApkArchive.canPrefetch(entries: List<ApkEntry>, capacity: Int, maxBytes: Int): Boolean {
    if (!supportsReadAhead || entries.size < 2) return false
    val pool = 2L * (capacity.toLong() + INFLATE_BLOCK + 1)
    if (pool > minOf(maxBytes, options.maxBufferBytes)) return false

    // If quotas could select which entry succeeds, keep the serial order of the charges.
    // Allow a local header plus a long name and either a ZIP64 extra field or a descriptor.
    // Each variable field may straddle two pages. Overflow probes cost at most one byte.
    val context = currentCoroutineContext()
    val budget = session.budget
    val headerAllowance = 5L * budget.maxWindowBytes
    val remaining = budget.lock.withLock { budget.inputLeft to budget.outputLeft }
    var input = remaining.first
    var output = remaining.second
    for (entry in entries) {
        context.ensureActive()
        if (!entry.isDeflated || entry.flags and 0x41 != 0 || entry.size > capacity) return false
        if (entry.compressedSize > input - headerAllowance || entry.size >= output) return false
        input -= entry.compressedSize + headerAllowance
        output -= entry.size + 1
    }
    return true
}

private class OrderedInflation(
    private val scope: CoroutineScope,
    archive: ApkArchive,
    private val entries: List<ApkEntry>,
    capacity: Int,
) : DexReadAhead {
    private val buffers = Array(2) { DexBuffer(archive, capacity) }
    private val pending = arrayOfNulls<Deferred<Result<BinaryInput>>>(2)

    private fun start(index: Int) {
        val slot = index % 2
        pending[slot] = scope.async(Dispatchers.Default) {
            try {
                Result.success(buffers[slot].read(entries[index]))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                // Only the ordered consumer decides how errors affect partial results.
                Result.failure(failure)
            }
        }
    }

    override suspend fun read(index: Int): BinaryInput {
        currentCoroutineContext().ensureActive()
        if (index == 0) start(0)
        // The preceding view was closed before this call, so its slot is now available.
        if (index + 1 < entries.size) start(index + 1)
        return checkNotNull(pending[index % 2]).await().getOrThrow()
    }

    override fun close() {
        for (task in pending) task?.cancel()
    }
}
