@file:OptIn(
    InternalDecoderApi::class,
    kotlin.concurrent.atomics.ExperimentalAtomicApi::class,
    kotlin.experimental.ExperimentalObjCRefinement::class,
)

package io.github.libchecker.kapk.spi

import kotlin.concurrent.atomics.AtomicReference
import kotlin.native.HiddenFromObjC

private val installed = AtomicReference<DeflateBackendV1?>(null)

@InternalDecoderApi
@HiddenFromObjC
fun registerNativeDecoderV1(decoder: DeflateBackendV1) {
    check(installed.compareAndSet(null, decoder) || installed.load() === decoder)
}

@InternalDecoderApi
@HiddenFromObjC
fun hasNativeDecoderV1(): Boolean = installed.load() != null

internal actual fun platformDecoder(): DeflateBackendV1? = installed.load()
