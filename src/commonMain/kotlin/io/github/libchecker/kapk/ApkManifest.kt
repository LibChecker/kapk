package io.github.libchecker.kapk

data class ManifestQuery(
    val sdk: Boolean = false,
    val application: Boolean = false,
    val permissions: Boolean = false,
    val features: Boolean = false,
    val components: Boolean = false,
    val intentFilters: Boolean = false,
    val metadata: Boolean = false,
) {
    init {
        require(!intentFilters || components) { "Intent filters require component declarations" }
    }

    companion object {
        val Identity = ManifestQuery()
        val Basic = ManifestQuery(sdk = true, application = true)
        val Full = ManifestQuery(
            sdk = true, application = true, permissions = true, features = true,
            components = true, intentFilters = true, metadata = true,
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

data class SdkInfo(val min: AndroidValue?, val target: AndroidValue?, val max: AndroidValue?)

data class ManifestApplication(
    val name: String?,
    val label: AndroidValue?,
    val icon: AndroidValue?,
    val debuggable: Boolean?,
    val allowBackup: Boolean?,
    val extractNativeLibs: Boolean?,
    val hasCode: Boolean?,
    val attributes: List<XmlAttribute>,
)

data class UsesPermission(val name: String, val maxSdk: Int?, val declaration: String)
data class UsesFeature(val name: String?, val required: Boolean?, val glEsVersion: Int?)
data class Metadata(val name: String, val value: AndroidValue?, val resource: AndroidValue?)

enum class ComponentKind { ACTIVITY, ALIAS, SERVICE, RECEIVER, PROVIDER }

data class IntentFilter(
    val priority: Int?,
    val actions: List<String>,
    val categories: List<String>,
    val data: List<List<XmlAttribute>>,
)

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
)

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
)
