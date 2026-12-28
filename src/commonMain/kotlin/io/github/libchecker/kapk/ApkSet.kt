package io.github.libchecker.kapk

import io.github.libchecker.kapk.io.BudgetExceeded
import io.github.libchecker.kapk.io.Limit
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

data class ApkMember(val identity: ApkIdentity, val archive: ApkArchive)

/** A caller-selected base and its splits. Validation covers manifest identity, not signer trust. */
class ApkSet private constructor(val base: ApkMember, val splits: List<ApkMember>) {
    val members: List<ApkMember> = listOf(base) + splits

    companion object {
        /** The caller retains ownership of every archive, including on validation failure. */
        @Throws(Exception::class)
        suspend fun borrow(base: ApkArchive, splits: List<ApkArchive> = emptyList()): ParseResult<ApkSet> =
            assemble(base, splits, emptySet())

        internal suspend fun assemble(
            base: ApkArchive,
            splits: List<ApkArchive>,
            bundleConfigs: Set<ApkArchive>,
        ): ParseResult<ApkSet> = parse {
            if (splits.size > 4096) throw BudgetExceeded(Limit.ENTRIES)
            suspend fun member(archive: ApkArchive): ApkMember {
                val id = archive.readManifest(ManifestQuery.Identity).getOrThrow().identity
                return ApkMember(id, archive)
            }
            val root = member(base)
            val identity = root.identity
            require(identity.splitName == null && identity.configForSplit == null && identity.isFeatureSplit != true) {
                "Expected a base APK"
            }
            val named = mutableMapOf<String, ApkMember>()
            for (archive in splits) {
                val child = member(archive)
                val id = child.identity
                // Bundletool 1.18.3 omits versionCodeMajor on generated configuration splits.
                val omittedMajor = archive in bundleConfigs && id.versionCodeMajor == null &&
                    identity.versionCodeMajor != null && id.isFeatureSplit != true &&
                    id.versionCode == identity.versionCode?.and(0xffffffffL)
                require(id.packageName == identity.packageName && (id.versionCode == identity.versionCode || omittedMajor)) {
                    "Mismatched split package or version"
                }
                val name = requireNotNull(id.splitName?.takeIf { it.isNotBlank() }) { "Unnamed split" }
                require(named.put(name, child) == null) { "Duplicate split $name" }
            }
            val provided = identity.splitTypes + named.values.flatMap { it.identity.splitTypes }
            val requiredTypes = identity.requiredSplitTypes + named.values.flatMap { it.identity.requiredSplitTypes }
            val missing = requiredTypes - provided
            if (missing.isNotEmpty()) throw ApkException(ParseIssue(IssueKind.MISSING, "Missing split types $missing"))
            fun dependencies(id: ApkIdentity) = id.usesSplits + listOfNotNull(id.configForSplit?.takeIf { it.isNotEmpty() })
            val pending = mutableMapOf<String, Int>()
            val dependents = mutableMapOf<String, MutableList<String>>()
            for (id in listOf(identity) + named.values.map { it.identity }) {
                currentCoroutineContext().ensureActive()
                val required = dependencies(id).distinct()
                for (name in required) {
                    if (name !in named) throw ApkException(ParseIssue(IssueKind.MISSING, "Missing split $name"))
                    if (id.splitName != null) dependents.getOrPut(name) { mutableListOf() }.add(id.splitName)
                }
                if (id.splitName != null) pending[id.splitName] = required.size
            }
            val ready = ArrayDeque(pending.filterValues { it == 0 }.keys)
            var visited = 0
            while (ready.isNotEmpty()) {
                val name = ready.removeFirst()
                visited++
                for (dependent in dependents[name].orEmpty()) {
                    val left = pending.getValue(dependent) - 1
                    pending[dependent] = left
                    if (left == 0) ready.addLast(dependent)
                }
            }
            require(visited == named.size) { "Cyclic split dependency" }
            ApkSet(root, named.values.sortedBy { it.identity.splitName })
        }
    }

    @Throws(Exception::class)
    suspend fun nativeLibraries(): ParseResult<List<NativeLibrary>> = parse { issues ->
        buildList {
            for (member in members) {
                val name = member.identity.splitName
                val libraries = member.archive.nativeLibraries().collect(name, issues).orEmpty()
                for (library in libraries) add(library.copy(splitName = name))
            }
        }
    }

    val resources = ApkSetResources(this)

    @Throws(Exception::class)
    suspend fun locales(): ParseResult<Set<String>> = resources.locales()

    @Throws(Exception::class)
    suspend fun resolve(id: Int, locale: String? = null, fallback: Boolean = true): ParseResult<ResourceValue?> =
        resources.resolve(id, locale, fallback)
}

class ApkSetResources internal constructor(private val set: ApkSet) : ResourceResolver() {
    override fun checkOpen() = set.members.forEach { it.archive.checkOpen() }

    private fun <T> ParseResult<T>.from(member: ApkMember, issues: MutableList<ParseIssue>): T? =
        if (this is ParseResult.Failure && issue.kind == IssueKind.MISSING) null
        else collect(member.identity.splitName, issues)

    @Throws(Exception::class)
    override suspend fun locales(): ParseResult<Set<String>> = parse { issues ->
        buildSet {
            for (member in set.members) {
                addAll(member.archive.resources.locales().from(member, issues).orEmpty())
            }
        }
    }

    @Throws(Exception::class)
    override suspend fun values(id: Int): ParseResult<List<ResourceValue>> = parse { issues ->
        buildList {
            for (member in set.members) {
                val values = member.archive.resources.values(id).from(member, issues)
                for (value in values.orEmpty()) add(value.copy(splitName = member.identity.splitName))
            }
        }
    }

    /** Prefer the exact locale across the set before falling back to the default. */
    override suspend fun matching(
        id: Int,
        tag: String?,
        issues: MutableList<ParseIssue>,
    ): List<ResourceValue> = buildList {
        for (member in set.members) {
            val name = member.identity.splitName
            try {
                val matches = member.archive.resources.matching(id, tag, issues)
                for (value in matches) add(value.copy(splitName = name))
            } catch (e: Exception) {
                val issue = e.asIssue()
                if (issue.kind != IssueKind.MISSING) issues += issue.at(name)
            }
        }
    }
}

private fun ParseIssue.at(split: String?) = copy(message = "${split ?: "base"}: $message")

internal fun <T> ParseResult<T>.collect(split: String?, problems: MutableList<ParseIssue>): T? = when (this) {
    is ParseResult.Complete -> value
    is ParseResult.Partial -> {
        problems += issues.map { it.at(split) }
        value
    }
    is ParseResult.Failure -> {
        problems += issues.map { it.at(split) }
        null
    }
}
