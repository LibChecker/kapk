package io.github.libchecker.kapk

@DslMarker
annotation class DexScanDsl

@DexScanDsl
class DexGroupBuilder internal constructor() {
    private var owner: String? = null
    private var prefix: String? = null
    private val strings = mutableSetOf<String>()
    private val methods = mutableSetOf<DexMethodPattern>()

    fun className(name: String) {
        require(owner == null && prefix == null) { "Use one class selector per alternative" }
        owner = classDescriptor(name)
    }

    fun classPrefix(name: String) {
        require(owner == null && prefix == null) { "Use one class selector per alternative" }
        prefix = descriptorPrefix(name)
    }

    /** Match a const-string operand in the same class as the other requirements. */
    fun string(value: String) {
        strings += value
    }

    /** Omitting parameters matches any overload. Use callsNoArgs for an empty signature. */
    fun calls(owner: String, name: String, vararg parameters: String) {
        calls(DexMethodPattern(owner, name, parameters.toList().takeIf { it.isNotEmpty() }))
    }

    fun callsNoArgs(owner: String, name: String) {
        calls(DexMethodPattern(owner, name, emptyList()))
    }

    fun calls(pattern: DexMethodPattern) {
        methods += pattern.descriptors()
    }

    internal fun build(): DexClassFilter {
        require(owner != null || prefix != null || strings.isNotEmpty() || methods.isNotEmpty()) {
            "A group needs a class, string or call"
        }
        return DexClassFilter(owner, prefix, strings.toSet(), methods.toSet())
    }
}

@DexScanDsl
class DexAnnotationsBuilder internal constructor() {
    private val names = mutableSetOf<String>()
    private val sites = mutableSetOf<DexAnnotationSite>()
    private val owners = mutableSetOf<String>()

    fun elements(vararg names: String) {
        this.names.addAll(names)
    }

    fun sites(vararg sites: DexAnnotationSite) {
        this.sites.addAll(sites)
    }

    fun owners(vararg owners: String) {
        owners.mapTo(this.owners, ::classDescriptor)
    }

    internal fun build(types: Array<out String>) = DexAnnotationQuery(
        sites = sites.toSet().ifEmpty { setOf(DexAnnotationSite.CLASS) },
        types = types.mapTo(mutableSetOf(), ::classDescriptor).ifEmpty { null },
        elements = names.toSet().ifEmpty { null },
        owners = owners.toSet().ifEmpty { null },
    )
}

@DexScanDsl
class DexScanBuilder internal constructor() {
    private val groups = mutableMapOf<String, MutableList<DexClassFilter>>()
    private var annotations: DexAnnotationQuery? = null
    private val prefixes = mutableSetOf<String>()
    private val strings = mutableSetOf<String>()
    var maxPrefixMatchChars: Int = 16384

    /** Repeat a group name to supply another alternative in declaration order. */
    fun group(name: String, configure: DexGroupBuilder.() -> Unit) {
        require(name.isNotBlank())
        groups.getOrPut(name) { mutableListOf() }.add(DexGroupBuilder().apply(configure).build())
    }

    fun annotations(vararg types: String, configure: DexAnnotationsBuilder.() -> Unit = {}) {
        require(annotations == null) { "Specify annotation types together in one annotations block" }
        annotations = DexAnnotationsBuilder().apply(configure).build(types)
    }

    fun stringPrefix(prefix: String) {
        prefixes += prefix
    }

    fun poolString(value: String) {
        strings += value
    }

    internal fun build() = DexScanQuery(
        groups.mapValues { it.value.toList() }, annotations, prefixes.toSet(), strings.toSet(), maxPrefixMatchChars,
    )
}

fun dexScanQuery(configure: DexScanBuilder.() -> Unit): DexScanQuery = DexScanBuilder().apply(configure).build()

suspend fun ApkArchive.scanDex(
    scope: DexEntryScope = DexEntryScope.ROOT,
    limits: DexLimits = DexLimits(),
    configure: DexScanBuilder.() -> Unit,
): ParseResult<DexArchiveResult> = scanDex(dexScanQuery(configure), scope, limits)

suspend fun ApkSet.scanDex(
    scope: DexEntryScope = DexEntryScope.ROOT,
    limits: DexLimits = DexLimits(),
    configure: DexScanBuilder.() -> Unit,
): ParseResult<DexArchiveResult> = scanDex(dexScanQuery(configure), scope, limits)

suspend fun DexView.scan(configure: DexScanBuilder.() -> Unit): ParseResult<DexScanResult> =
    scan(dexScanQuery(configure))
