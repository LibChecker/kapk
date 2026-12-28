package io.github.libchecker.kapk

enum class ManifestField {
    SDK, APPLICATION, PERMISSIONS, FEATURES, COMPONENTS, INTENT_FILTERS,
    METADATA, ROOT_ATTRIBUTES, OVERLAY, STATIC_LIBRARIES, PROPERTIES,
}

/** Identity is always available. Component metadata and properties also need COMPONENTS. */
class ManifestQuery private constructor(val fields: Set<ManifestField>) {
    constructor() : this(Basic.fields)

    /** Source-compatible named flags. For new queries use of() or add fields to a preset. */
    constructor(
        sdk: Boolean = false,
        application: Boolean = false,
        permissions: Boolean = false,
        features: Boolean = false,
        components: Boolean = false,
        intentFilters: Boolean = false,
        metadata: Boolean = false,
        rootAttributes: Boolean = false,
        overlay: Boolean = false,
        staticLibraries: Boolean = false,
        properties: Boolean = false,
    ) : this(buildSet {
        if (sdk) add(ManifestField.SDK)
        if (application) add(ManifestField.APPLICATION)
        if (permissions) add(ManifestField.PERMISSIONS)
        if (features) add(ManifestField.FEATURES)
        if (components || intentFilters) add(ManifestField.COMPONENTS)
        if (intentFilters) add(ManifestField.INTENT_FILTERS)
        if (metadata) add(ManifestField.METADATA)
        if (rootAttributes) add(ManifestField.ROOT_ATTRIBUTES)
        if (overlay) add(ManifestField.OVERLAY)
        if (staticLibraries) add(ManifestField.STATIC_LIBRARIES)
        if (properties) add(ManifestField.PROPERTIES)
    })

    val sdk = ManifestField.SDK in fields
    val application = ManifestField.APPLICATION in fields
    val permissions = ManifestField.PERMISSIONS in fields
    val features = ManifestField.FEATURES in fields
    val components = ManifestField.COMPONENTS in fields
    val intentFilters = ManifestField.INTENT_FILTERS in fields
    val metadata = ManifestField.METADATA in fields
    val rootAttributes = ManifestField.ROOT_ATTRIBUTES in fields
    val overlay = ManifestField.OVERLAY in fields
    val staticLibraries = ManifestField.STATIC_LIBRARIES in fields
    val properties = ManifestField.PROPERTIES in fields

    operator fun plus(field: ManifestField): ManifestQuery = if (field in fields) this else from(fields + field)

    /** Dropping components also drops their intent filters. */
    operator fun minus(field: ManifestField): ManifestQuery = when {
        field !in fields -> this
        field == ManifestField.COMPONENTS -> from(fields - field - ManifestField.INTENT_FILTERS)
        else -> from(fields - field)
    }

    override fun equals(other: Any?) = other is ManifestQuery && fields == other.fields
    override fun hashCode() = fields.hashCode()
    override fun toString() = "ManifestQuery($fields)"

    companion object {
        private fun from(requested: Collection<ManifestField>) = ManifestQuery(buildSet {
            addAll(requested)
            if (ManifestField.INTENT_FILTERS in this) add(ManifestField.COMPONENTS)
        })

        fun of(vararg fields: ManifestField): ManifestQuery = from(fields.asList())

        val Identity = of()
        val Basic = of(ManifestField.SDK, ManifestField.APPLICATION, ManifestField.ROOT_ATTRIBUTES, ManifestField.OVERLAY)
        val Full = from(ManifestField.entries)
    }
}
