package io.github.libchecker.kapk.dex

import io.github.libchecker.kapk.DexClassFilter
import io.github.libchecker.kapk.DexMethodPattern
import io.github.libchecker.kapk.DexScanQuery
import io.github.libchecker.kapk.DexUse
import io.github.libchecker.kapk.binary.checkedInt
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

// An unreadable *unused* table row cannot invalidate a real call. Drop just the
// optimization and resolve IDs at their use sites. Never catch cancellation or quotas here.
private suspend inline fun <T> prefilter(block: () -> T): T? = try {
    block()
} catch (_: IllegalArgumentException) {
    null
} catch (_: CharacterCodingException) {
    null
}

internal class Candidate(
    val group: String,
    val alternative: Int,
    val filter: DexClassFilter,
    val ownerId: Int?,
    val stringIds: IntArray?,
    val methodIds: IntArray?,
) {
    var stringUse: DexUse? = null
    var methodUse: DexUse? = null
    val needsString get() = stringUse == null && filter.strings.isNotEmpty()
    val needsMethod get() = methodUse == null && filter.methods.isNotEmpty()
    val classOnly get() = filter.strings.isEmpty() && filter.methods.isEmpty()
}

/** The compact ID sets live for one logical DEX. Method IDs are sorted by owner, then name. */
internal class Candidates(private val dex: DexAccess) {
    private val strings = mutableMapOf<String, Int>()
    private val owners = mutableMapOf<String, Int>()
    private val methods = mutableMapOf<DexMethodPattern, List<Int>>()

    private suspend fun stringId(value: String) = strings.getOrPut(value) { dex.findString(value) ?: -1 }

    suspend fun ownerId(name: String): Int = owners.getOrPut(name) {
        val target = stringId(name)
        if (target < 0) return@getOrPut -1
        var low = 0
        var high = dex.header.types
        while (low < high) {
            val mid = (low + high) ushr 1
            val index = dex.file.input.read(dex.file.types.at(mid), 4).readU32Le().checkedInt()
            dex.file.strings.at(index)
            when {
                index == target -> return@getOrPut mid
                index < target -> low = mid + 1
                else -> high = mid
            }
        }
        -1
    }

    suspend fun matchingMethods(pattern: DexMethodPattern): List<Int> = methods.getOrPut(pattern) {
        val owner = ownerId(pattern.owner)
        val name = stringId(pattern.name)
        if (owner < 0 || name < 0) return@getOrPut emptyList()
        suspend fun compare(id: Int): Int {
            val item = dex.file.input.read(dex.file.methods.at(id), 8)
            val type = item.readU16Le()
            dex.file.types.at(type)
            if (type != owner) return type.compareTo(owner)
            item.skip(2)
            val index = item.readU32Le().checkedInt()
            dex.file.strings.at(index)
            return index.compareTo(name)
        }
        var low = 0
        var high = dex.header.methods
        while (low < high) {
            val mid = (low + high) ushr 1
            if (compare(mid) < 0) low = mid + 1 else high = mid
        }
        val result = mutableListOf<Int>()
        while (low < dex.header.methods && compare(low) == 0) {
            currentCoroutineContext().ensureActive()
            dex.charge()
            if (pattern.parameters == null && pattern.returnType == null || pattern.matches(dex.method(low))) {
                result += low
            }
            low++
        }
        result
    }

    suspend fun compile(query: DexScanQuery, resolveAtUse: Boolean): List<Candidate> = buildList {
        val context = currentCoroutineContext()
        for ((group, alternatives) in query.groups) {
            for ((order, filter) in alternatives.withIndex()) {
                context.ensureActive()
                dex.charge()
                if (resolveAtUse) {
                    add(Candidate(group, order, filter, null, null, null))
                    continue
                }
                val owner = filter.owner?.let { prefilter { ownerId(it) } }
                if (owner == -1) continue
                val stringIds = prefilter {
                    filter.strings.map { stringId(it) }.filter { it >= 0 }.sorted().toIntArray()
                }
                if (filter.strings.isNotEmpty() && stringIds?.isEmpty() == true) continue
                val methodIds = prefilter {
                    filter.methods.flatMap { matchingMethods(it) }.distinct().sorted().toIntArray()
                }
                // Even a negative method table must not hide an invalid invoke operand.
                add(Candidate(group, order, filter, owner, stringIds, methodIds))
            }
        }
    }
}
