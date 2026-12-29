package io.github.libchecker.kapk.dex

import io.github.libchecker.kapk.DexAnnotation
import io.github.libchecker.kapk.DexClassHit
import io.github.libchecker.kapk.DexClassProgress
import io.github.libchecker.kapk.DexReferenceKind
import io.github.libchecker.kapk.DexScanQuery
import io.github.libchecker.kapk.DexScanResult
import io.github.libchecker.kapk.DexUse
import io.github.libchecker.kapk.DexVisit
import io.github.libchecker.kapk.ParseIssue
import io.github.libchecker.kapk.binary.checkedInt
import io.github.libchecker.kapk.userCallback
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** State belongs to one logical DEX. Only completed hits leave the class that supplied them. */
internal class DexScanner(
    private val dex: DexAccess,
    private val query: DexScanQuery,
    private val issues: MutableList<ParseIssue>,
) {
    private val walker = CodeWalker(dex, issues)
    private val hits = mutableMapOf<String, DexClassHit>()
    private val pending = mutableListOf<Candidate>()
    private var ownerIndex = -1
    private var validatedOwner = false
    private var classIndex = -1
    private var descriptor: String? = null
    private var eligibleGroups = 0
    private var wantStrings = false
    private var wantMethods = false
    private var stringIds: IntArray? = null
    private var methodIds: IntArray? = null

    suspend fun scan(
        resolveAtUse: Boolean,
        checkCancelled: (() -> Unit)?,
        onClass: DexClassProgress?,
    ): DexScanResult {
        if (checkCancelled != null) userCallback { checkCancelled() }
        val strings = poolMatches()
        val annotations = mutableListOf<DexAnnotation>()
        val emit: (DexAnnotation) -> Unit = { annotations.add(it) }
        val candidates = try {
            Candidates(dex).compile(query, resolveAtUse)
        } catch (e: Exception) {
            walker.record("query preparation", e)
            emptyList()
        }
        val reader = query.annotations?.let { AnnotationReader(dex, it) }
        eligibleGroups = candidates.map { it.group }.toSet().size
        stringIds = union(candidates) { it.stringIds }
        methodIds = union(candidates) { it.methodIds }
        val index = dex.callers
        val indexed = index != null && reader == null && candidates.isNotEmpty() &&
            candidates.none { it.classOnly } && stringIds != null && methodIds != null
        if (indexed) {
            visitIndex(checkNotNull(index), candidates)
        } else if (reader != null || candidates.isNotEmpty()) {
            val context = currentCoroutineContext()
            val projection = ClassProjection.create(dex, query.annotations, candidates, context)
            val prefixOnly = projection?.checksPrefix == true && candidates.all { it.filter.ownerPrefix != null }
            val cursor = InstructionCursor(dex)
            walker.walk({ type, ordinal, definition ->
                if (checkCancelled != null && ordinal % 64 == 0) userCallback { checkCancelled() }
                if (onClass != null) userCallback { onClass.onClass(ordinal, dex.header.classes) }
                if (reader != null) {
                    try {
                        if (projection != null) {
                            projection.annotations(type, definition, query.annotations.elements, emit)
                        } else reader.visitClass(definition, emit)
                    } catch (e: Exception) {
                        walker.record("class $ordinal annotations", e)
                    }
                }
                if (hits.size < eligibleGroups && prefixOnly && !projection.acceptsOwner(type)) {
                    pending.clear()
                    return@walk false
                }
                if (hits.size < eligibleGroups) {
                    beginClass(type, ordinal, candidates, projection)
                } else pending.clear()
                if (reader == null && finished()) walker.stop()
                pending.isNotEmpty()
            }) { method ->
                method.readCode()
                if (method.units == 0) return@walk DexVisit.CONTINUE
                method.checkOwner()
                cursor.reset(method)
                while (cursor.more(method)) {
                    if (!cursor.hasWindow(method)) cursor.fill(method)
                    val target = cursor.nextReference(method, walker, context, checkCancelled, wantStrings, wantMethods, stringIds, methodIds)
                    if (target >= 0L) {
                        cursor.checkTarget(target)
                        walker.instructions++
                        continue
                    }
                    if (target == -2L) continue
                    val kind = checkNotNull(cursor.kind)
                    walker.operand(method.index, cursor.position) {
                        dex.checkOperand(kind, cursor.id, cursor.proto)
                        if (relevant(kind, cursor.id)) accept(method.index, cursor.position, kind, cursor.id)
                    }
                    if (pending.isEmpty()) {
                        return@walk if (reader == null && finished()) DexVisit.STOP else DexVisit.SKIP_CLASS
                    }
                }
                DexVisit.CONTINUE
            }
        }
        currentCoroutineContext().ensureActive()
        if (checkCancelled != null) userCallback { checkCancelled() }
        return DexScanResult(hits, strings, annotations, walker.summary(), indexed)
    }

    private suspend fun poolMatches(): List<String> {
        val found = mutableMapOf<Int, String>()
        for (value in query.poolStrings) {
            if (walker.exhausted) break
            try {
                dex.findString(value)?.let { found[it] = value }
            } catch (e: Exception) {
                walker.record("exact string lookup", e)
            }
        }
        for (prefix in query.stringPrefixes) {
            if (walker.exhausted) break
            try {
                var i = dex.lowerBound(prefix)
                while (i < dex.header.strings && dex.string(i, prefix.length, true) == prefix) {
                    dex.charge()
                    if (i !in found) dex.string(i, query.maxPrefixMatchChars, false)?.let { found[i] = it }
                    i++
                }
            } catch (e: Exception) {
                walker.record("string prefix lookup", e)
            }
        }
        return found.keys.sorted().map { found.getValue(it) }
    }

    private inline fun union(candidates: List<Candidate>, ids: (Candidate) -> IntArray?): IntArray? {
        val result = mutableSetOf<Int>()
        for (candidate in candidates) {
            val values = ids(candidate) ?: return null
            for (id in values) result += id
        }
        return result.sorted().toIntArray()
    }

    private fun finished() = hits.size == eligibleGroups && pending.isEmpty()

    private suspend fun owner(): String {
        descriptor?.let { return it }
        val value = if (validatedOwner) dex.materializeOwner(ownerIndex) else dex.type(ownerIndex)
        descriptor = value
        return value
    }

    private suspend fun beginClass(
        type: Int,
        ordinal: Int,
        candidates: List<Candidate>,
        projection: ClassProjection? = null,
    ) {
        ownerIndex = type
        classIndex = ordinal
        descriptor = null
        validatedOwner = false
        pending.clear()
        for (candidate in candidates) {
            if (candidate.group in hits) continue
            val filter = candidate.filter
            if (candidate.ownerId != null && candidate.ownerId != type) continue
            if (candidate.ownerId == null && filter.owner != null && filter.owner != owner()) continue
            if (filter.ownerPrefix != null) {
                // A failed prefix only excludes this candidate. Other groups can still use this class.
                if (projection?.checksPrefix == true) {
                    val matched = projection.acceptsOwner(type)
                    validatedOwner = true
                    if (!matched) continue
                } else if (!owner().startsWith(filter.ownerPrefix)) continue
            }
            candidate.stringUse = null
            candidate.methodUse = null
            if (candidate.classOnly) hit(candidate) else pending += candidate
        }
        project()
    }

    private suspend fun hit(candidate: Candidate) {
        hits[candidate.group] = DexClassHit(owner(), classIndex, candidate.alternative, candidate.stringUse, candidate.methodUse)
    }

    private fun project() {
        wantStrings = pending.any { it.needsString }
        wantMethods = pending.any { it.needsMethod }
    }

    private fun relevant(kind: DexReferenceKind, id: Int): Boolean {
        val selected = if (kind == DexReferenceKind.STRING) stringIds else methodIds
        return selected == null || selected.containsId(id)
    }

    private suspend fun accept(caller: Int, pc: Int, kind: DexReferenceKind, id: Int) {
        var changed = false
        var i = 0
        while (i < pending.size) {
            val candidate = pending[i]
            val filter = candidate.filter
            if (kind == DexReferenceKind.STRING && candidate.needsString) {
                val ids = candidate.stringIds
                val matches = if (ids != null) ids.containsId(id) else dex.text(id) in filter.strings
                if (matches) {
                    candidate.stringUse = DexUse(caller, pc, id)
                    changed = true
                }
            } else if (kind == DexReferenceKind.METHOD && candidate.needsMethod) {
                val ids = candidate.methodIds
                val matches = if (ids != null) ids.containsId(id) else {
                    val target = dex.method(id)
                    filter.methods.any { it.matches(target) }
                }
                if (matches) {
                    candidate.methodUse = DexUse(caller, pc, id)
                    changed = true
                }
            }
            if (!candidate.needsString && !candidate.needsMethod) {
                hit(candidate)
                // Earlier alternatives still have priority until this class ends.
                pending.removeAll { it.group == candidate.group && it.alternative >= candidate.alternative }
            } else i++
        }
        if (changed) project()
    }

    private suspend fun visitIndex(index: CallerIndex, candidates: List<Candidate>) {
        index.visit(checkNotNull(stringIds), checkNotNull(methodIds)) { ordinal, caller, pc, kind, id ->
            if (classIndex != ordinal) {
                if (hits.size == eligibleGroups) return@visit false
                val owner = dex.classDef(ordinal).readU32Le().checkedInt()
                beginClass(owner, ordinal, candidates)
            }
            accept(caller, pc, kind, id)
            !finished()
        }
    }
}

internal fun IntArray.containsId(id: Int): Boolean {
    var lo = 0
    var hi = lastIndex
    while (lo <= hi) {
        val mid = (lo + hi) ushr 1
        val value = this[mid]
        if (value == id) return true
        if (value < id) lo = mid + 1 else hi = mid - 1
    }
    return false
}
