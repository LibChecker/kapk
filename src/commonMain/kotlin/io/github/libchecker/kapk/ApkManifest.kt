package io.github.libchecker.kapk

data class ManifestQuery(
    val sdk: Boolean = false,
    val application: Boolean = false,
    val permissions: Boolean = false,
    val features: Boolean = false,
    val components: Boolean = false,
    val intentFilters: Boolean = false,
    val metadata: Boolean = false,
    val rootAttributes: Boolean = false,
    val overlay: Boolean = false,
    val staticLibraries: Boolean = false,
    val properties: Boolean = false,
) {
    init {
        require(!intentFilters || components) { "Intent filters require component declarations" }
    }

    companion object {
        val Identity = ManifestQuery()
        val Basic = ManifestQuery(sdk = true, application = true, rootAttributes = true, overlay = true)
        val Full = ManifestQuery(
            sdk = true, application = true, permissions = true, features = true,
            components = true, intentFilters = true, metadata = true,
            rootAttributes = true, overlay = true, staticLibraries = true, properties = true,
        )
    }
}

data class ApkIdentity(
    val packageName: String,
    val versionCode: Long?,
    val versionName: AndroidValue?,
    val splitName: String?,
    val configForSplit: String?,
    val isFeatureSplit: Boolean?,
    val usesSplits: List<String>,
    val versionCodeMajor: Int?,
    val splitTypes: Set<String>,
    val requiredSplitTypes: Set<String>,
)

data class SdkInfo(
    val min: AndroidValue?,
    val target: AndroidValue?,
    val max: AndroidValue?,
    val attributes: List<XmlAttribute> = emptyList(),
)

data class ManifestApplication(
    val name: String?,
    val label: AndroidValue?,
    val icon: AndroidValue?,
    val debuggable: Boolean?,
    val allowBackup: Boolean?,
    val extractNativeLibs: Boolean?,
    val hasCode: Boolean?,
    val attributes: List<XmlAttribute>,
) {
    val process get() = attributes.android("process")?.value?.text
    val theme get() = attributes.android("theme")?.value
    val localeConfig get() = attributes.android("localeConfig", 0x0101065b)?.value
}

data class UsesPermission(val name: String, val maxSdk: Int?, val declaration: String)
data class UsesFeature(val name: String?, val required: Boolean?, val glEsVersion: Int?)
data class Metadata(val name: String, val value: AndroidValue?, val resource: AndroidValue?) {
    /** A resource ID and a value that references a resource have different Android semantics. */
    val resourceId get() = resource?.reference?.takeIf { it != 0 }
    val effectiveValue get() = if (resourceId != null) resource else value
}

data class StaticLibrary(
    val name: String,
    val version: Int,
    val certDigest: String,
    val additionalCertificates: List<String>,
)

data class ManifestOverlay(val attributes: List<XmlAttribute>) {
    val targetPackage get() = attributes.android("targetPackage")?.value?.text
    val category get() = attributes.android("category")?.value?.text
    val priority get() = attributes.android("priority")?.value?.integer
    val isStatic get() = attributes.android("isStatic")?.value?.boolean
}

enum class ComponentKind { ACTIVITY, ALIAS, SERVICE, RECEIVER, PROVIDER }

data class IntentFilter(
    val priority: Int?,
    val actions: List<String>,
    val categories: List<String>,
    val data: List<List<XmlAttribute>>,
    val attributes: List<XmlAttribute> = emptyList(),
) {
    val icon get() = attributes.android("icon")?.value
    val schemes get() = data.mapNotNull { it.android("scheme")?.stringValue }
}

data class ManifestComponent(
    val kind: ComponentKind,
    val name: String,
    val qualifiedName: String,
    val exported: Boolean?,
    val enabled: Boolean?,
    val process: String?,
    val targetActivity: String?,
    val authorities: String?,
    val metadata: List<Metadata>?,
    val intentFilters: List<IntentFilter>?,
    val attributes: List<XmlAttribute>,
    val properties: List<Metadata>? = null,
) {
    val icon get() = attributes.android("icon")?.value
    val enabledValue get() = attributes.android("enabled")?.value
    val exportedValue get() = attributes.android("exported")?.value
}

/** The query distinguishes an omitted section from a section missing in the manifest. */
data class ApkManifest(
    val identity: ApkIdentity,
    val query: ManifestQuery,
    val sdk: SdkInfo?,
    val application: ManifestApplication?,
    val permissions: List<UsesPermission>?,
    val features: List<UsesFeature>?,
    val components: List<ManifestComponent>?,
    val applicationMetadata: List<Metadata>?,
    val rootAttributes: List<XmlAttribute>? = null,
    val overlay: ManifestOverlay? = null,
    val staticLibraries: List<StaticLibrary>? = null,
    val applicationProperties: List<Metadata>? = null,
) {
    val sharedUserId get() = rootAttributes?.android("sharedUserId")?.value?.text
    val compileSdkVersion get() = rootAttributes?.android("compileSdkVersion")?.value?.integer

    companion object {
        /** Accept an already inflated manifest from a caller-owned archive. */
        @Throws(Exception::class)
        suspend fun read(xml: ByteArray, query: ManifestQuery = ManifestQuery.Basic): ParseResult<ApkManifest> =
            parse { issues -> ManifestReader(query, issues).read(xml) }
    }
}
