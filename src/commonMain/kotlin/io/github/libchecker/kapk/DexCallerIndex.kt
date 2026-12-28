package io.github.libchecker.kapk

import io.github.libchecker.kapk.dex.CallerIndex
import io.github.libchecker.kapk.io.BudgetExceeded
import io.github.libchecker.kapk.io.Limit
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

data class DexCallerIndexStats(val bytes: Long, val references: Int, val traversal: DexTraversal)

/**
 * Opt in to a reverse index on this view. The cap counts primitive array storage.
 * A cancelled, malformed or over-budget construction leaves no partial index behind.
 */
@Throws(Exception::class)
suspend fun DexView.prepareCallerIndex(maxBytes: Long): ParseResult<DexCallerIndexStats> = parse {
    val dex = access()
    val existing = dex.callers
    if (existing != null) {
        if (existing.bytes > maxBytes) throw BudgetExceeded(Limit.INDEX)
        existing.stats
    } else {
        val index = CallerIndex(header, maxBytes)
        val query = DexCodeQuery(references = setOf(DexReferenceKind.METHOD, DexReferenceKind.STRING))
        val traversal = visitReferenceIds(query) { owner, caller, offset, _, kind, id, _ ->
            index.add(owner, caller, offset, kind, id)
            DexVisit.CONTINUE
        }.getOrThrow()
        index.finish(traversal)
        currentCoroutineContext().ensureActive()
        dex.callers = index
        index.stats
    }
}

@Throws(Exception::class)
suspend fun DexView.dropCallerIndex() {
    access().callers = null
}
