package io.github.libchecker.kapk

import io.github.libchecker.kapk.dex.Candidates
import io.github.libchecker.kapk.dex.containsId

/** A class definition with its logical DEX and class_def ordinal. */
data class DexClassLocation(val file: DexFile, val classIndex: Int, val descriptor: String)

/** A direct method operand. All three IDs belong to the DexView that supplied the result. */
data class DexCallSite(
    val classIndex: Int,
    val callerMethodIndex: Int,
    val codeUnitOffset: Int,
    val targetMethodIndex: Int,
)

private suspend fun ApkArchive.anyClass(
    scope: DexEntryScope,
    limits: DexLimits,
    matches: (String) -> Boolean,
): ParseResult<Boolean> = visitDexClasses(scope, limits) { _, _, descriptor ->
    if (matches(descriptor)) DexFileVisit.STOP else DexFileVisit.CONTINUE
}.map { it.stopped }

suspend fun ApkArchive.hasClass(
    name: String,
    scope: DexEntryScope = DexEntryScope.ROOT,
    limits: DexLimits = DexLimits(),
): ParseResult<Boolean> {
    val target = classDescriptor(name)
    return anyClass(scope, limits) { it == target }
}

suspend fun ApkArchive.hasClassPrefix(
    prefix: String,
    scope: DexEntryScope = DexEntryScope.ROOT,
    limits: DexLimits = DexLimits(),
): ParseResult<Boolean> {
    val target = descriptorPrefix(prefix)
    return anyClass(scope, limits) { it.startsWith(target) }
}

/** Search the string pool, including values that never occur in an instruction. */
suspend fun ApkArchive.hasString(
    value: String,
    scope: DexEntryScope = DexEntryScope.ROOT,
    limits: DexLimits = DexLimits(),
): ParseResult<Boolean> = scanDex(DexScanQuery(poolStrings = setOf(value)), scope, limits)
    .map { result -> result.files.any { value in it.result.strings } }

/** Search const-string and const-string/jumbo operands. */
suspend fun ApkArchive.usesString(
    value: String,
    scope: DexEntryScope = DexEntryScope.ROOT,
    limits: DexLimits = DexLimits(),
): ParseResult<Boolean> = scanDex(scope, limits) { group("use") { string(value) } }
    .map { result -> result.files.any { "use" in it.result.matches } }

private fun <T> List<T>.limited(truncated: Boolean): ParseResult<List<T>> =
    if (truncated) ParseResult.Partial(this, listOf(ParseIssue(IssueKind.BUDGET, "DEX match limit exceeded")))
    else ParseResult.Complete(this)

suspend fun ApkArchive.findClasses(
    prefix: String,
    scope: DexEntryScope = DexEntryScope.ROOT,
    limits: DexLimits = DexLimits(),
    maxMatches: Int = 100_000,
): ParseResult<List<DexClassLocation>> {
    require(maxMatches >= 0)
    val target = descriptorPrefix(prefix)
    val hits = mutableListOf<DexClassLocation>()
    return visitDexClasses(scope, limits) { file, ordinal, name ->
        if (name.startsWith(target)) {
            if (hits.size >= maxMatches) return@visitDexClasses DexFileVisit.STOP
            hits += DexClassLocation(file, ordinal, name)
        }
        DexFileVisit.CONTINUE
    }.flatMap { hits.limited(it.stopped) }
}

/** A type ID can belong to an external class. Use hasClass to check for a definition. */
suspend fun DexView.findType(type: String): ParseResult<Int?> {
    val descriptor = Dex.descriptor(type)
    return parse { Candidates(access()).ownerId(descriptor).takeIf { it >= 0 } }
}

/** Sorted method IDs, including external references. Resolve a hit with methodAt. */
suspend fun DexView.findMethods(pattern: DexMethodPattern): ParseResult<List<Int>> {
    val target = pattern.descriptors()
    return parse { Candidates(access()).matchingMethods(target) }
}

/** Reuses an explicit caller index when present. Otherwise scans method operands once. */
suspend fun DexView.findCallers(
    pattern: DexMethodPattern,
    maxMatches: Int = 100_000,
): ParseResult<List<DexCallSite>> {
    require(maxMatches >= 0)
    return findMethods(pattern).flatMap { methods ->
        val hits = mutableListOf<DexCallSite>()
        val ids = methods.toIntArray()
        val index = access().callers
        fun accept(owner: Int, caller: Int, pc: Int, id: Int): Boolean {
            if (hits.size >= maxMatches) return false
            hits += DexCallSite(owner, caller, pc, id)
            return true
        }
        if (index != null) {
            var truncated = false
            index.visit(intArrayOf(), ids) { owner, caller, pc, _, id ->
                truncated = !accept(owner, caller, pc, id)
                !truncated
            }
            hits.limited(truncated)
        } else {
            val query = DexCodeQuery(references = setOf(DexReferenceKind.METHOD))
            visitReferenceIds(query) { owner, caller, pc, _, _, id, _ ->
                if (ids.containsId(id) && !accept(owner, caller, pc, id)) DexVisit.STOP else DexVisit.CONTINUE
            }.flatMap { hits.limited(it.stopped) }
        }
    }
}
