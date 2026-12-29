@file:OptIn(InternalDecoderApi::class)

package io.github.libchecker.kapk.spi

/** Resolve only on a qualifying read. Absence is normal, including in a core-only R8 build. */
private val decoder by lazy {
    try {
        val type = Class.forName(
            "io.github.libchecker.kapk.libdeflate.ProviderV1",
            false,
            DeflateBackendV1::class.java.classLoader,
        )
        if (DeflateBackendV1::class.java.isAssignableFrom(type)) {
            type.getConstructor().newInstance() as DeflateBackendV1
        } else null
    } catch (_: ReflectiveOperationException) {
        null
    } catch (_: LinkageError) {
        null
    } catch (_: SecurityException) {
        null
    }
}

internal actual fun platformDecoder(): DeflateBackendV1? = decoder
