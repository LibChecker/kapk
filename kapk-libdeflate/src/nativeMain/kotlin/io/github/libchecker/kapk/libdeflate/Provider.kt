@file:OptIn(
    io.github.libchecker.kapk.spi.InternalDecoderApi::class,
    kotlinx.cinterop.ExperimentalForeignApi::class,
    kotlin.ExperimentalStdlibApi::class,
)

package io.github.libchecker.kapk.libdeflate

import io.github.libchecker.kapk.libdeflate.c.kapk_inflate_v1
import io.github.libchecker.kapk.spi.DeflateBackendV1
import io.github.libchecker.kapk.spi.registerNativeDecoderV1
import kotlinx.cinterop.*
import kotlin.native.EagerInitialization

private class Cancellation(val poll: () -> Boolean) {
    var failure: Throwable? = null
}

private fun pollDecoder(context: COpaquePointer?): Int {
    val state = checkNotNull(context).asStableRef<Cancellation>().get()
    return try {
        if (state.poll()) 1 else 0
    } catch (t: Throwable) {
        // No Kotlin exception may unwind through C.
        state.failure = t
        1
    }
}

private object NativeDecoder : DeflateBackendV1 {
    override fun inflate(
        input: ByteArray, count: Int, output: ByteArray, length: Int, cancelled: () -> Boolean,
    ): Int {
        require(input !== output && count in 1..input.size && length in 1..output.size)
        val state = Cancellation(cancelled)
        val reference = StableRef.create(state)
        try {
            val n = input.usePinned { src ->
                output.usePinned { dst ->
                    kapk_inflate_v1(
                        src.addressOf(0), count, dst.addressOf(0), length,
                        staticCFunction(::pollDecoder), reference.asCPointer(),
                    )
                }
            }
            state.failure?.let { throw it }
            if (n >= 0) Libdeflate.record()
            return n
        } finally {
            reference.dispose()
        }
    }
}

/** Explicit, idempotent activation for linkers that discard an unreferenced dependency. */
fun installLibdeflate() = registerNativeDecoderV1(NativeDecoder)

// Kotlin 2.5 only. Consumers that strip unused KLIBs can call installLibdeflate().
@Suppress("DEPRECATION")
@EagerInitialization
private val register = installLibdeflate()
