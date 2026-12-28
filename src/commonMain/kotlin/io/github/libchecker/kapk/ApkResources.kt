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

class ApkResources internal constructor(private val archive: ApkArchive) : ResourceResolver() {
    override fun checkOpen() = archive.checkOpen()

    private val lock = Mutex()
    private var table: ResourceTable? = null

    internal fun clear() {
        table = null
    }

    private suspend fun table(candidate: ApkEntry? = null): ResourceTable {
        archive.checkOpen()
        currentCoroutineContext().ensureActive()
        table?.let { return it }
        val entry = candidate ?: archive.requireEntry("resources.arsc")
        val input = archive.binaryInput(entry)
        val loaded = ResourceTable.read(input, entry.size)
        currentCoroutineContext().ensureActive()
        table = loaded
        return loaded
    }

    /** Locale tags declared by nonempty type chunks, without Android fallback. */
    @Throws(Exception::class)
    override suspend fun locales(): ParseResult<Set<String>> = locales(null)

    internal suspend fun locales(candidate: ApkEntry?): ParseResult<Set<String>> =
        parse { lock.withLock { table(candidate).locales() } }

    /** All configurations for this ID. No other resource values are decoded. */
    @Throws(Exception::class)
    override suspend fun values(id: Int): ParseResult<List<ResourceValue>> = parse {
        lock.withLock { table().values(id) }
    }

    override suspend fun matching(id: Int, tag: String?, issues: MutableList<ParseIssue>): List<ResourceValue> = lock.withLock {
        table().values(id) { !it.hasOtherQualifiers && it.locale.equals(tag, ignoreCase = true) }
    }
}

/** Common resource queries for a single APK or a validated set of APKs. */
sealed class ResourceResolver {
    internal abstract fun checkOpen()
    internal abstract suspend fun matching(id: Int, tag: String?, issues: MutableList<ParseIssue>): List<ResourceValue>

    @Throws(Exception::class)
    abstract suspend fun locales(): ParseResult<Set<String>>

    @Throws(Exception::class)
    abstract suspend fun values(id: Int): ParseResult<List<ResourceValue>>

    /** Follows aliases through exact locale and unqualified configurations only. */
    @Throws(Exception::class)
    suspend fun resolve(id: Int, locale: String? = null, fallback: Boolean = true): ParseResult<ResourceValue?> =
        parse { issues -> resolveReferences(id, locale, fallback, issues, referenced = false) }

    @Throws(Exception::class)
    suspend fun resolveString(id: Int, locale: String? = null, fallback: Boolean = true): ParseResult<String?> =
        resolve(id, locale, fallback).map { it?.value?.text }

    /** A missing attribute or @null is different from an unresolved nonzero reference. */
    @Throws(Exception::class)
    suspend fun resolveString(
        value: AndroidValue?,
        locale: String? = null,
        fallback: Boolean = true,
    ): ParseResult<String?> = parse { issues ->
        checkOpen()
        currentCoroutineContext().ensureActive()
        when {
            value == null || value.type == 0 || value.reference == 0 -> null
            value.type == 3 -> requireNotNull(value.text) { "Missing typed string" }
            value.reference != null ->
                resolveReferences(value.data, locale, fallback, issues, referenced = true)?.value?.text
            else -> throw UnsupportedOperationException("Expected a string or resource reference")
        }
    }
}

private suspend fun ResourceResolver.resolveReferences(
    id: Int,
    locale: String?,
    fallback: Boolean,
    issues: MutableList<ParseIssue>,
    referenced: Boolean,
): ResourceValue? {
    val visited = mutableSetOf<Int>()
    var current = id
    var last: ResourceValue? = null
    while (true) {
        currentCoroutineContext().ensureActive()
        require(visited.add(current)) { "Resource reference cycle" }
        if (visited.size > 32) throw BudgetExceeded(Limit.DEPTH)
        suspend fun match(tag: String?): ResourceValue? {
            val matches = matching(current, tag, issues)
            if (matches.size > 1) throw ApkException(ParseIssue(IssueKind.AMBIGUOUS, "Multiple configurations for $current"))
            return matches.singleOrNull()
        }
        val selected = match(locale) ?: if (fallback && locale != null) match(null) else null
        if (selected == null) {
            if (last != null || referenced && (locale == null || fallback)) {
                issues += ParseIssue(IssueKind.MISSING, "Unresolved reference $current")
            }
            return last
        }
        val next = selected.value.reference ?: return selected
        if (next == 0) return null
        current = next
        last = selected
    }
}
