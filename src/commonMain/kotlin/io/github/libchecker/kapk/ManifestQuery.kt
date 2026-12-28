package io.github.libchecker.kapk

enum class ManifestField {
    SDK, APPLICATION, PERMISSIONS, FEATURES, COMPONENTS, INTENT_FILTERS,
    METADATA, ROOT_ATTRIBUTES, OVERLAY, STATIC_LIBRARIES, PROPERTIES,
}

// Internal mask only. No serialized representation depends on the enum ordinals.
private val ManifestField.bit: Int get() = 1 shl ordinal
private fun ManifestField.include(enabled: Boolean): Int = if (enabled) bit else 0

/** Identity is always available. Component metadata and properties also need COMPONENTS. */
class ManifestQuery private constructor(requested: Int) {
    private val mask = if (requested and ManifestField.INTENT_FILTERS.bit != 0) {
        requested or ManifestField.COMPONENTS.bit
    } else requested

    constructor() : this(Basic.mask)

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
    ) : this(
        ManifestField.SDK.include(sdk) or
        ManifestField.APPLICATION.include(application) or
        ManifestField.PERMISSIONS.include(permissions) or
        ManifestField.FEATURES.include(features) or
        ManifestField.COMPONENTS.include(components) or
        ManifestField.INTENT_FILTERS.include(intentFilters) or
        ManifestField.METADATA.include(metadata) or
        ManifestField.ROOT_ATTRIBUTES.include(rootAttributes) or
        ManifestField.OVERLAY.include(overlay) or
        ManifestField.STATIC_LIBRARIES.include(staticLibraries) or
        ManifestField.PROPERTIES.include(properties),
    )

    /** A detached snapshot. Cache comparisons use the mask directly. */
    val fields: Set<ManifestField> get() = ManifestField.entries.filterTo(mutableSetOf()) { it in this }

    operator fun contains(field: ManifestField): Boolean = mask and field.bit != 0
    internal fun covers(other: ManifestQuery): Boolean = mask and other.mask == other.mask

    val sdk = ManifestField.SDK in this
    val application = ManifestField.APPLICATION in this
    val permissions = ManifestField.PERMISSIONS in this
    val features = ManifestField.FEATURES in this
    val components = ManifestField.COMPONENTS in this
    val intentFilters = ManifestField.INTENT_FILTERS in this
    val metadata = ManifestField.METADATA in this
    val rootAttributes = ManifestField.ROOT_ATTRIBUTES in this
    val overlay = ManifestField.OVERLAY in this
    val staticLibraries = ManifestField.STATIC_LIBRARIES in this
    val properties = ManifestField.PROPERTIES in this

    operator fun plus(field: ManifestField): ManifestQuery =
        if (field in this) this else ManifestQuery(mask or field.bit)

    /** Dropping components also drops their intent filters. */
    operator fun minus(field: ManifestField): ManifestQuery {
        if (field !in this) return this
        val drop = if (field == ManifestField.COMPONENTS) field.bit or ManifestField.INTENT_FILTERS.bit else field.bit
        return ManifestQuery(mask and drop.inv())
    }

    override fun equals(other: Any?) = other is ManifestQuery && mask == other.mask
    override fun hashCode() = mask
    override fun toString() = "ManifestQuery($fields)"

    companion object {
        init {
            check(ManifestField.entries.size <= Int.SIZE_BITS)
        }

        fun of(vararg fields: ManifestField): ManifestQuery =
            ManifestQuery(fields.fold(0) { mask, field -> mask or field.bit })

        val Identity = of()
        val Basic = of(ManifestField.SDK, ManifestField.APPLICATION, ManifestField.ROOT_ATTRIBUTES, ManifestField.OVERLAY)
        val Full = of(*ManifestField.entries.toTypedArray())
    }
}
