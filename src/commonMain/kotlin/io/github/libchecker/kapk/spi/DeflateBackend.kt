@file:OptIn(kotlin.experimental.ExperimentalObjCRefinement::class)

package io.github.libchecker.kapk.spi

import kotlin.native.HiddenFromObjC

/** Binary protocol for the matching kapk add-on. Not an application extension point. */
@RequiresOptIn("Internal kapk decoder protocol. Use matching core and add-on versions.")
@Retention(AnnotationRetention.BINARY)
annotation class InternalDecoderApi

/**
 * A synchronous, thread-safe raw decoder. The arrays are borrowed only for this call.
 * Return the logical output length, or the bitwise complement of bytes produced on
 * invalid data or cancellation. Count one extra byte for overflow, without storing it.
 */
@InternalDecoderApi
@HiddenFromObjC
fun interface DeflateBackendV1 {
    /** May decline the optional workspace before any compressed input is read. */
    fun allocateInput(size: Int): ByteArray? = ByteArray(size)

    fun inflate(input: ByteArray, count: Int, output: ByteArray, length: Int, cancelled: () -> Boolean): Int
}

@InternalDecoderApi
internal expect fun platformDecoder(): DeflateBackendV1?
