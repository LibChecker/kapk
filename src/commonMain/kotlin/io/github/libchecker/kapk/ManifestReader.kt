package io.github.libchecker.kapk

import io.github.libchecker.kapk.io.BudgetExceeded
import io.github.libchecker.kapk.io.Limit

private val componentKinds = mapOf(
    "activity" to ComponentKind.ACTIVITY,
    "activity-alias" to ComponentKind.ALIAS,
    "service" to ComponentKind.SERVICE,
    "receiver" to ComponentKind.RECEIVER,
    "provider" to ComponentKind.PROVIDER,
)

private val permissionTags = setOf("uses-permission", "uses-permission-sdk-23", "uses-permission-sdk-m")
private val rootFields = setOf(
    "package", "split", "configForSplit", "versionCode", "versionCodeMajor", "versionName", "isFeatureSplit",
    "splitTypes", "requiredSplitTypes",
)

private fun XmlEvent.Start.attr(key: String, namespace: String? = ANDROID_NAMESPACE): AndroidValue? {
    var value: AndroidValue? = null
    for (attr in attributes) {
        if (attr.name.local == key && attr.name.namespace == namespace) {
            require(value == null) { "Duplicate attribute $key" }
            value = attr.value
        }
    }
    return value
}

private fun String.qualify(pkg: String) = when {
    startsWith('.') -> pkg + this
    '.' !in this -> "$pkg.$this"
    else -> this
}

internal class ManifestReader(
    private val query: ManifestQuery,
    private val issues: MutableList<ParseIssue>,
) {
    private lateinit var identity: ApkIdentity
    private val splits = mutableListOf<String>()
    private val permissions = mutableListOf<UsesPermission>()
    private val features = mutableListOf<UsesFeature>()
    private val components = mutableListOf<ManifestComponent>()
    private val appMetadata = mutableListOf<Metadata>()
    private var sdk: SdkInfo? = null
    private var application: ManifestApplication? = null
    private var inApplication = false
    private var seenApplication = false
    private var component: ComponentBuilder? = null
    private var filter: FilterBuilder? = null

    private fun readAttributes(depth: Int, tag: XmlName): Boolean {
        if (tag.namespace != null) return false
        val local = tag.local
        return when (depth) {
            0 -> true
            1 -> when (local) {
                "uses-split" -> true
                "uses-sdk" -> query.sdk
                "application" -> query.application
                "uses-feature" -> query.features
                in permissionTags -> query.permissions
                else -> false
            }
            2 -> inApplication && ((query.components && local in componentKinds) ||
                (query.metadata && local == "meta-data"))
            3 -> component != null && ((query.intentFilters && local == "intent-filter") ||
                (query.metadata && local == "meta-data"))
            4 -> filter != null && (local == "action" || local == "category" || local == "data")
            else -> false
        }
    }

    suspend fun read(bytes: ByteArray): ApkManifest {
        BinaryXml.decode(bytes, ::readAttributes, { depth, _, attr -> depth != 0 || attr.local in rootFields }, ::invalidValue) { event ->
            when (event) {
                is XmlEvent.Start -> start(event)
                is XmlEvent.End -> end(event.depth)
                else -> Unit
            }
        }
        return ApkManifest(
            identity.copy(usesSplits = buildList { addAll(splits) }), query, sdk, application, permissions.takeIf { query.permissions },
            features.takeIf { query.features }, components.takeIf { query.components },
            appMetadata.takeIf { query.metadata },
        )
    }

    private fun start(tag: XmlEvent.Start) {
        if (tag.depth == 0) {
            require(tag.name == XmlName(null, "manifest")) { "Expected manifest root" }
            identity = readIdentity(tag)
            return
        }
        if (tag.name.namespace != null) return
        val local = tag.name.local
        when (tag.depth) {
            1 -> when (local) {
                "uses-split" -> splits += requireNotNull(tag.attr("name")?.text?.takeIf { it.isNotBlank() })
                "uses-sdk" -> if (query.sdk) {
                    require(sdk == null) { "Duplicate uses-sdk" }
                    sdk = SdkInfo(tag.attr("minSdkVersion"), tag.attr("targetSdkVersion"), tag.attr("maxSdkVersion"))
                }
                "application" -> {
                    require(!seenApplication) { "Duplicate application" }
                    seenApplication = true
                    inApplication = true
                    if (query.application) {
                        application = ManifestApplication(
                            tag.attr("name")?.text, tag.attr("label"), tag.attr("icon"),
                            tag.attr("debuggable")?.boolean, tag.attr("allowBackup")?.boolean,
                            tag.attr("extractNativeLibs")?.boolean, tag.attr("hasCode")?.boolean, tag.attributes,
                        )
                    }
                }
                in permissionTags -> if (query.permissions) {
                    name(tag)?.let { permissions += UsesPermission(it, tag.attr("maxSdkVersion")?.integer, local) }
                }
                "uses-feature" -> if (query.features) {
                    features += UsesFeature(tag.attr("name")?.text, tag.attr("required")?.boolean, tag.attr("glEsVersion")?.integer)
                }
            }
            2 -> if (inApplication) {
                val kind = componentKinds[local]
                if (kind != null && query.components) {
                    name(tag)?.let { component = ComponentBuilder(kind, it, tag) }
                } else if (local == "meta-data" && query.metadata) {
                    metadata(tag)?.let { appMetadata += it }
                }
            }
            3 -> component?.let { parent ->
                if (local == "meta-data" && query.metadata) {
                    metadata(tag)?.let { parent.metadata += it }
                } else if (local == "intent-filter" && query.intentFilters) {
                    filter = FilterBuilder(tag.attr("priority")?.integer)
                }
            }
            4 -> filter?.let { parent ->
                when (local) {
                    "category" -> name(tag)?.let { parent.categories += it }
                    "action" -> name(tag)?.let { parent.actions += it }
                    "data" -> parent.data.add(tag.attributes)
                }
            }
        }
    }

    private fun readIdentity(tag: XmlEvent.Start): ApkIdentity {
        fun text(name: String) = tag.attr(name, null)?.let { requireNotNull(it.text) { "Invalid $name" } }
        fun code(name: String) = tag.attr(name)?.let { requireNotNull(it.integer) { "Invalid $name" } }
        val pkg = requireNotNull(text("package")?.takeIf { it.isNotBlank() }) { "Missing package" }
        val low = code("versionCode")
        val major = code("versionCodeMajor")
        val version = if (low == null && major == null) null
        else ((major ?: 0).toLong() shl 32) or ((low ?: 0).toLong() and 0xffffffffL)
        fun types(name: String) = tag.attr(name)?.text.orEmpty().split(',').map { it.trim() }.filter { it.isNotBlank() }.toSet()
        return ApkIdentity(
            pkg, version, tag.attr("versionName"), text("split"), text("configForSplit"),
            tag.attr("isFeatureSplit")?.boolean, splits, major, types("splitTypes"), types("requiredSplitTypes"),
        )
    }

    private fun invalidValue(attr: XmlName, line: Long) {
        if (issues.size >= 1024) throw BudgetExceeded(Limit.NODES)
        issues += ParseIssue(IssueKind.MALFORMED, "Invalid ${attr.local} at line $line")
    }

    private fun name(tag: XmlEvent.Start): String? {
        val name = tag.attr("name")?.text
        if (!name.isNullOrBlank()) return name
        if (issues.size >= 1024) throw BudgetExceeded(Limit.NODES)
        issues += ParseIssue(IssueKind.MALFORMED, "Missing name on ${tag.name.local} at line ${tag.line}")
        return null
    }

    private fun metadata(tag: XmlEvent.Start) = name(tag)?.let { Metadata(it, tag.attr("value"), tag.attr("resource")) }

    private fun end(depth: Int) {
        when (depth) {
            3 -> filter?.let {
                component!!.filters.add(IntentFilter(it.priority, it.actions, it.categories, it.data))
                filter = null
            }
            2 -> component?.let {
                val tag = it.tag
                components += ManifestComponent(
                    it.kind, it.name, it.name.qualify(identity.packageName), tag.attr("exported")?.boolean,
                    tag.attr("enabled")?.boolean, tag.attr("process")?.text, tag.attr("targetActivity")?.text,
                    tag.attr("authorities")?.text, it.metadata.takeIf { query.metadata },
                    it.filters.takeIf { query.intentFilters }, tag.attributes,
                )
                component = null
            }
            1 -> inApplication = false
        }
    }

    private class ComponentBuilder(val kind: ComponentKind, val name: String, val tag: XmlEvent.Start) {
        val metadata = mutableListOf<Metadata>()
        val filters = mutableListOf<IntentFilter>()
    }

    private class FilterBuilder(val priority: Int?) {
        val actions = mutableListOf<String>()
        val categories = mutableListOf<String>()
        val data = mutableListOf<List<XmlAttribute>>()
    }
}
