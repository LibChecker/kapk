package io.github.libchecker.kapk.container

import io.github.libchecker.kapk.DeviceSpec

internal data class Choices<T>(val values: List<T>, val alternatives: List<T>) {
    val all = values + alternatives
    fun accepts(preferred: T?): Boolean = if (values.isEmpty()) preferred == null else preferred in values
}

internal data class Targeting(
    val sdk: Choices<Int>? = null,
    val abi: Choices<String>? = null,
    val density: Choices<Int>? = null,
    val language: Choices<String>? = null,
    val unsupported: Boolean = false,
) {
    fun matches(device: DeviceSpec): Boolean {
        if (unsupported) throw UnsupportedOperationException("Select APK paths explicitly for this targeting dimension")
        sdk?.let { choices ->
            if (!choices.accepts(choices.all.filter { it <= device.sdk }.maxOrNull())) return false
        }
        abi?.let { choices ->
            require(device.abis.isNotEmpty()) { "Device ABI list required" }
            if (!choices.accepts(device.abis.firstOrNull { it in choices.all })) return false
        }
        density?.let { choices ->
            val dpi = requireNotNull(device.densityDpi) { "Screen density required" }
            if (!choices.accepts(preferredDensity(dpi, choices.all))) return false
        }
        language?.let { choices ->
            val tags = device.locales.map { it.substringBefore('-').lowercase() }
            if (choices.values.isNotEmpty()) return tags.any { it in choices.values }
            return tags.any { it !in choices.alternatives }
        }
        return true
    }
}

private fun preferredDensity(dpi: Int, densities: List<Int>): Int? {
    val low = densities.filter { it <= dpi }.maxOrNull()
    val high = densities.filter { it >= dpi }.minOrNull()
    if (low == null) return high
    if (high == null || low == high) return low
    // Android favors scaling a higher density asset down over scaling a lower one up.
    return if ((2L * low - dpi) * high > dpi.toLong() * dpi) low else high
}

internal data class Descriptor(
    val path: String,
    val base: Boolean,
    val targeting: Targeting = Targeting(),
    val module: String = "base",
    val onDemand: Boolean = false,
    val splitId: String? = null,
    val bundleConfig: Boolean = false,
)

internal data class Variant(
    val number: Int,
    val members: List<Descriptor>,
    val targeting: Targeting = Targeting(),
)
