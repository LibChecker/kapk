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

// Freeze parser-owned lists before a complete result can enter the archive cache.
private fun <T> List<T>.snapshot(): List<T> = if (isEmpty()) emptyList() else buildList(size) { addAll(this@snapshot) }

/** Protect cached split declarations from mutation, including through a Java iterator. */
private class SplitTypes(text: String) : AbstractSet<String>() {
    private val names = mutableSetOf<String>().apply {
        for (part in text.split(',')) {
            val name = part.trim()
            if (name.isNotEmpty()) add(name)
        }
    }

    override val size get() = names.size
    override fun contains(element: String) = element in names
    override fun iterator(): Iterator<String> = object : Iterator<String> by names.iterator() {}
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
    private val appProperties = mutableListOf<Metadata>()
    private val libraries = mutableListOf<StaticLibrary>()
    private var library: LibraryBuilder? = null
    private var rootAttributes: List<XmlAttribute>? = null
    private var overlay: ManifestOverlay? = null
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
                "overlay" -> query.overlay
                "uses-feature" -> query.features
                in permissionTags -> query.permissions
                else -> false
            }
            2 -> inApplication && when (local) {
                "uses-static-library" -> query.staticLibraries
                "property" -> query.properties
                "meta-data" -> query.metadata
                else -> query.components && local in componentKinds
            }
            3 -> when (local) {
                "additional-certificate" -> library != null
                "property" -> component != null && query.properties
                "meta-data" -> component != null && query.metadata
                "intent-filter" -> component != null && query.intentFilters
                else -> false
            }
            4 -> filter != null && (local == "action" || local == "category" || local == "data")
            else -> false
        }
    }

    suspend fun read(bytes: ByteArray): ApkManifest {
        BinaryXml.decode(
            bytes, ::readAttributes,
            { depth, _, attr -> depth != 0 || query.rootAttributes || attr.local in rootFields },
            ::invalidValue,
        ) { event ->
            when (event) {
                is XmlEvent.Start -> start(event)
                is XmlEvent.End -> end(event.depth)
                else -> Unit
            }
        }
        return ApkManifest(
            identity.copy(usesSplits = splits.snapshot()), query, sdk, application,
            permissions.takeIf { query.permissions }?.snapshot(),
            features.takeIf { query.features }?.snapshot(), components.takeIf { query.components }?.snapshot(),
            appMetadata.takeIf { query.metadata }?.snapshot(), rootAttributes, overlay,
            libraries.takeIf { query.staticLibraries }?.snapshot(), appProperties.takeIf { query.properties }?.snapshot(),
        )
    }

    private fun start(tag: XmlEvent.Start) {
        if (tag.depth == 0) {
            require(tag.name == XmlName(null, "manifest")) { "Expected manifest root" }
            identity = readIdentity(tag)
            if (query.rootAttributes) rootAttributes = tag.attributes
            return
        }
        if (tag.name.namespace != null) return
        val local = tag.name.local
        when (tag.depth) {
            1 -> when (local) {
                "uses-split" -> splits += requireNotNull(tag.attr("name")?.text?.takeIf { it.isNotBlank() })
                "uses-sdk" -> if (query.sdk) {
                    require(sdk == null) { "Duplicate uses-sdk" }
                    sdk = SdkInfo(tag.attr("minSdkVersion"), tag.attr("targetSdkVersion"), tag.attr("maxSdkVersion"), tag.attributes)
                }
                "overlay" -> if (query.overlay) {
                    require(overlay == null) { "Duplicate overlay" }
                    overlay = ManifestOverlay(tag.attributes)
                }
                "application" -> {
                    require(!seenApplication) { "Duplicate application" }
                    seenApplication = true
                    inApplication = true
                    if (query.application) {
                        application = ManifestApplication(
                            tag.attr("name")?.text, tag.attr("label"), tag.attr("icon"),
                            tag.attr("debuggable")?.asBoolean(), tag.attr("allowBackup")?.asBoolean(),
                            tag.attr("extractNativeLibs")?.asBoolean(), tag.attr("hasCode")?.asBoolean(), tag.attributes,
                        )
                    }
                }
                in permissionTags -> if (query.permissions) {
                    name(tag)?.let { permissions += UsesPermission(it, tag.declaration("maxSdkVersion")?.integer, local) }
                }
                "uses-feature" -> if (query.features) {
                    features += UsesFeature(tag.attr("name")?.text, tag.attr("required")?.asBoolean(), tag.attr("glEsVersion")?.integer)
                }
            }
            2 -> if (inApplication) {
                val kind = componentKinds[local]
                if (kind != null && query.components) {
                    name(tag)?.let { component = ComponentBuilder(kind, it, tag) }
                } else if (local == "meta-data" && query.metadata) {
                    metadata(tag)?.let { appMetadata += it }
                } else if (local == "property" && query.properties) {
                    metadata(tag)?.let { appProperties += it }
                } else if (local == "uses-static-library" && query.staticLibraries) {
                    val name = name(tag) ?: return
                    val version = tag.declaration("version")?.integer
                    val digest = tag.declaration("certDigest")?.text
                    if (version == null || digest.isNullOrBlank()) {
                        malformed("Incomplete static library at line ${tag.line}")
                    } else {
                        library = LibraryBuilder(name, version, digest)
                    }
                }
            }
            3 -> when {
                local == "additional-certificate" && library != null -> {
                    val digest = tag.declaration("certDigest")?.text
                    if (digest.isNullOrBlank()) malformed("Missing certificate at line ${tag.line}")
                    else checkNotNull(library).certificates += digest
                }
                component != null -> {
                    val parent = checkNotNull(component)
                    when {
                        local == "meta-data" && query.metadata -> metadata(tag)?.let { parent.metadata += it }
                        local == "property" && query.properties -> metadata(tag)?.let { parent.properties += it }
                        local == "intent-filter" && query.intentFilters -> filter = FilterBuilder(tag)
                    }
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
        fun types(name: String): Set<String> = tag.attr(name)?.text?.let(::SplitTypes) ?: emptySet()
        return ApkIdentity(
            pkg, version, tag.attr("versionName"), text("split"), text("configForSplit"),
            tag.attr("isFeatureSplit")?.asBoolean(), splits, major, types("splitTypes"), types("requiredSplitTypes"),
        )
    }

    private fun invalidValue(attr: XmlName, line: Long) = malformed("Invalid ${attr.local} at line $line")

    private fun malformed(message: String) {
        if (issues.size >= 1024) throw BudgetExceeded(Limit.NODES)
        issues += ParseIssue(IssueKind.MALFORMED, message)
    }

    // Some older writers omit the namespace for declaration attributes. Never
    // apply this fallback to package, split, version codes or custom namespaces.
    private fun XmlEvent.Start.declaration(key: String) = attr(key) ?: attr(key, null)

    private fun name(tag: XmlEvent.Start): String? {
        val name = tag.declaration("name")?.text
        if (!name.isNullOrBlank()) return name
        malformed("Missing name on ${tag.name.local} at line ${tag.line}")
        return null
    }

    private fun metadata(tag: XmlEvent.Start) = name(tag)?.let { Metadata(it, tag.attr("value"), tag.attr("resource")) }

    private fun end(depth: Int) {
        when (depth) {
            3 -> filter?.let {
                component!!.filters.add(IntentFilter(it.tag.attr("priority")?.integer,
                    it.actions.snapshot(), it.categories.snapshot(), it.data.snapshot(), it.tag.attributes,
                ))
                filter = null
            }
            2 -> {
                library?.let { libraries += StaticLibrary(it.name, it.version, it.digest, it.certificates.snapshot()) }
                library = null
                component?.let {
                    val tag = it.tag
                    components += ManifestComponent(
                        it.kind, it.name, it.name.qualify(identity.packageName), tag.attr("exported")?.asBoolean(),
                        tag.attr("enabled")?.asBoolean(), tag.attr("process")?.text, tag.attr("targetActivity")?.text,
                        tag.attr("authorities")?.text, it.metadata.takeIf { query.metadata }?.snapshot(),
                        it.filters.takeIf { query.intentFilters }?.snapshot(), tag.attributes,
                        it.properties.takeIf { query.properties }?.snapshot(),
                    )
                    component = null
                }
            }
            1 -> inApplication = false
        }
    }

    private class LibraryBuilder(val name: String, val version: Int, val digest: String) {
        val certificates = mutableListOf<String>()
    }

    private class ComponentBuilder(val kind: ComponentKind, val name: String, val tag: XmlEvent.Start) {
        val metadata = mutableListOf<Metadata>()
        val properties = mutableListOf<Metadata>()
        val filters = mutableListOf<IntentFilter>()
    }

    private class FilterBuilder(val tag: XmlEvent.Start) {
        val actions = mutableListOf<String>()
        val categories = mutableListOf<String>()
        val data = mutableListOf<List<XmlAttribute>>()
    }
}
