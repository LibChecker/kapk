package io.github.libchecker.kapk

import io.github.libchecker.kapk.arsc.ResourceTable
import io.github.libchecker.kapk.binary.binaryInput
import io.github.libchecker.kapk.io.BudgetExceeded
import io.github.libchecker.kapk.io.Limit
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class ResourceConfig(
    val locale: String?,
    val density: Int,
    val sdk: Int,
    val hasOtherQualifiers: Boolean,
)

data class ResourceValue(
    val id: Int,
    val packageName: String,
    val type: String,
    val key: String,
    val config: ResourceConfig,
    val value: AndroidValue,
    val splitName: String? = null,
)

class ApkResources internal constructor(private val archive: ApkArchive) {
    private val lock = Mutex()
    private var table: ResourceTable? = null

    internal fun clear() {
        table = null
    }

    private suspend fun table(): ResourceTable {
        archive.checkOpen()
        currentCoroutineContext().ensureActive()
        table?.let { return it }
        val entry = archive.entry("resources.arsc")
        val input = if (entry.method == 0) {
            archive.zip.storedSource(entry).binaryInput()
        } else {
            archive.zip.readBytes(entry, archive.options.maxBufferBytes).binaryInput()
        }
        val loaded = ResourceTable.read(input, entry.size)
        currentCoroutineContext().ensureActive()
        table = loaded
        return loaded
    }

    /** Locale tags declared by nonempty type chunks, without Android fallback. */
    suspend fun locales(): ParseResult<Set<String>> = parse { lock.withLock { table().locales() } }

    /** All configurations for this ID. No other resource values are decoded. */
    suspend fun values(id: Int): ParseResult<List<ResourceValue>> = parse {
        lock.withLock { table().values(id) }
    }

    internal suspend fun matching(id: Int, tag: String?): List<ResourceValue> = lock.withLock {
        table().values(id) { !it.hasOtherQualifiers && it.locale.equals(tag, ignoreCase = true) }
    }

    /** Follows aliases through exact locale and unqualified configurations only. */
    suspend fun resolve(id: Int, locale: String? = null, fallback: Boolean = true): ParseResult<ResourceValue?> =
        parse { issues ->
            resolveReferences(id, locale, fallback, issues, ::matching)
        }

    suspend fun resolveString(id: Int, locale: String? = null, fallback: Boolean = true): ParseResult<String?> =
        when (val result = resolve(id, locale, fallback)) {
            is ParseResult.Complete -> ParseResult.Complete(result.value?.value?.text)
            is ParseResult.Partial -> ParseResult.Partial(result.value?.value?.text, result.issues)
            is ParseResult.Failure -> result
        }
}

internal suspend fun resolveReferences(
    id: Int,
    locale: String?,
    fallback: Boolean,
    issues: MutableList<ParseIssue>,
    values: suspend (Int, String?) -> List<ResourceValue>,
): ResourceValue? {
    val visited = mutableSetOf<Int>()
    var current = id
    var last: ResourceValue? = null
    while (true) {
        currentCoroutineContext().ensureActive()
        require(visited.add(current)) { "Resource reference cycle" }
        if (visited.size > 32) throw BudgetExceeded(Limit.DEPTH)
        suspend fun match(tag: String?): ResourceValue? {
            val matches = values(current, tag)
            if (matches.size > 1) throw ApkException(ParseIssue(IssueKind.AMBIGUOUS, "Multiple configurations for $current"))
            return matches.singleOrNull()
        }
        val selected = match(locale) ?: if (fallback && locale != null) match(null) else null
        if (selected == null) {
            if (last != null) issues += ParseIssue(IssueKind.MISSING, "Unresolved reference $current")
            return last
        }
        val next = selected.value.reference ?: return selected
        if (next == 0) return null
        current = next
        last = selected
    }
}
