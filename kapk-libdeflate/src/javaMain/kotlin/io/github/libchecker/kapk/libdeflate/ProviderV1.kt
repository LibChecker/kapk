package io.github.libchecker.kapk.libdeflate

import io.github.libchecker.kapk.spi.DeflateBackendV1
import io.github.libchecker.kapk.spi.InternalDecoderApi
import java.util.function.BooleanSupplier

internal expect fun loadDecoder()

/** Constructed once by kapk's optional decoder lookup. All failures here precede input I/O. */
@OptIn(InternalDecoderApi::class)
internal class ProviderV1 : DeflateBackendV1 {
    init {
        loadDecoder()
        check(NativeBridge.protocol() == 1) { "Unsupported kapk decoder protocol" }
    }

    override fun allocateInput(size: Int): ByteArray? = try {
        ByteArray(size)
    } catch (_: OutOfMemoryError) {
        null
    }

    override fun inflate(
        input: ByteArray, count: Int, output: ByteArray, length: Int, cancelled: () -> Boolean,
    ): Int {
        val n = NativeBridge.inflate(input, count, output, length, BooleanSupplier { cancelled() })
        if (n >= 0) Libdeflate.record()
        return n
    }
}

internal object NativeBridge {
    @JvmStatic external fun protocol(): Int
    @JvmStatic external fun inflate(
        input: ByteArray, count: Int, output: ByteArray, length: Int, cancelled: BooleanSupplier,
    ): Int
}
