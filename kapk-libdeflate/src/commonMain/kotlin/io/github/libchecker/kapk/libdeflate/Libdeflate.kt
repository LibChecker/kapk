@file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package io.github.libchecker.kapk.libdeflate

import kotlin.concurrent.atomics.AtomicLong

/** Diagnostics only. Reading this property neither loads nor enables the accelerator. */
object Libdeflate {
    private val calls = AtomicLong(0L)

    /** Successful raw decodes in this process, before ZIP size and CRC verification. */
    val decodedEntries: Long get() = calls.load()

    internal fun record(): Long {
        return calls.fetchAndAdd(1)
    }
}
