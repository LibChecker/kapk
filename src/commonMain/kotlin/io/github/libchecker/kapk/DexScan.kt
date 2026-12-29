package io.github.libchecker.kapk

import io.github.libchecker.kapk.dex.DexScanner

/** Null parameters match any overload. An empty list matches only no-argument methods. */
data class DexMethodPattern(
    val owner: String,
    val name: String,
    val parameters: List<String>? = null,
    val returnType: String? = null,
) {
    internal fun matches(target: DexMethod): Boolean =
        owner == target.owner && name == target.name &&
            (parameters == null || parameters == target.parameters) &&
            (returnType == null || returnType == target.returnType)
}

/** One class must satisfy every nonempty category. The alternatives in each category are ORed. */
data class DexClassFilter(
    val owner: String? = null,
    val ownerPrefix: String? = null,
    val strings: Set<String> = emptySet(),
    val methods: Set<DexMethodPattern> = emptySet(),
) {
    init {
        require(owner == null || ownerPrefix == null)
    }
}

data class DexScanQuery(
    /** Each key is an independent query. Values are alternatives in priority order. */
    val groups: Map<String, List<DexClassFilter>> = emptyMap(),
    val annotations: DexAnnotationQuery? = null,
    val stringPrefixes: Set<String> = emptySet(),
    val poolStrings: Set<String> = emptySet(),
    val maxPrefixMatchChars: Int = 16384,
) {
    init {
        require(groups.isNotEmpty() || annotations != null || stringPrefixes.isNotEmpty() || poolStrings.isNotEmpty()) {
            "A DEX scan needs a group, annotations or a string projection"
        }
        require(groups.values.none { it.isEmpty() } && maxPrefixMatchChars >= 0)
    }
}

data class DexUse(val methodIndex: Int, val codeUnitOffset: Int, val operandIndex: Int)

data class DexClassHit(
    val owner: String,
    val classIndex: Int,
    val alternative: Int,
    val stringUse: DexUse?,
    val methodUse: DexUse?,
)

data class DexScanResult(
    val matches: Map<String, DexClassHit>,
    val strings: List<String>,
    val annotations: List<DexAnnotation>,
    val traversal: DexTraversal,
    val usedCallerIndex: Boolean,
)

/** Class positions are local to one logical DEX. The first ordinal is zero. */
fun interface DexClassProgress {
    fun onClass(ordinal: Int, total: Int)
}

/** Only actual instruction operands can satisfy a class filter. Pool hits are reported separately. */
@Throws(Exception::class)
suspend fun DexView.scan(query: DexScanQuery): ParseResult<DexScanResult> =
    scan(query, resolveAtUse = false)

/**
 * [resolveAtUse] skips sorted ID prefilters and the caller index for class filters. Use it
 * when IDs may be duplicated or out of order. Separate string-pool projections still need
 * sorted strings. [onClass] receives the zero-based ordinal and total before each class
 * actually examined. Index hits, rejected queries and early stops may skip classes.
 * [checkCancelled] lets synchronous callers interrupt instruction scans between class callbacks.
 */
@Throws(Exception::class)
suspend fun DexView.scan(
    query: DexScanQuery,
    resolveAtUse: Boolean = false,
    checkCancelled: (() -> Unit)? = null,
    onClass: DexClassProgress? = null,
): ParseResult<DexScanResult> = parse { issues ->
    DexScanner(access(), query, issues).scan(resolveAtUse, checkCancelled, onClass)
}
