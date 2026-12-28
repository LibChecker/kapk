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

/** Only actual instruction operands can satisfy a class filter. Pool hits are reported separately. */
@Throws(Exception::class)
suspend fun DexView.scan(query: DexScanQuery): ParseResult<DexScanResult> = parse { issues ->
    DexScanner(access(), query, issues).scan()
}
