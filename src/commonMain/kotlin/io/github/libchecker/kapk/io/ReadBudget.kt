package io.github.libchecker.kapk.io

import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlinx.coroutines.sync.Mutex

internal enum class Limit { INPUT, OUTPUT, WINDOW, DEPTH, ENTRIES, NAMES, STRINGS, NODES, CODE, INDEX }

internal class BudgetExceeded(val limit: Limit) : Exception("Read limit exceeded: $limit")

/** Input and pages share a mutex. Output can be settled even by an already cancelled caller. */
@OptIn(ExperimentalAtomicApi::class)
internal class ReadBudget(
    inputBytes: Long,
    outputBytes: Long,
    val maxWindowBytes: Int = 64 * 1024,
    val maxDepth: Int = 16,
) {
    init {
        require(inputBytes >= 0 && outputBytes >= 0 && maxWindowBytes > 0 && maxDepth >= 0)
    }

    internal val lock = Mutex()

    // At most one optional workspace per shared budget, including nested sessions.
    val bulk = Mutex()

    fun reserveOutput(count: Int): Boolean {
        require(count >= 0)
        while (true) {
            val remaining = outputLeft
            if (count > remaining) return false
            if (output.compareAndSet(remaining, remaining - count)) return true
        }
    }

    fun releaseOutput(unused: Int) {
        require(unused >= 0)
        while (true) {
            val remaining = outputLeft
            if (output.compareAndSet(remaining, remaining + unused)) return
        }
    }

    var inputLeft = inputBytes
        private set
    private val output = AtomicLong(outputBytes)
    val outputLeft: Long get() = output.load()

    fun reserveInput(count: Long) {
        require(count >= 0)
        if (count > inputLeft) throw BudgetExceeded(Limit.INPUT)
        inputLeft -= count
    }

    fun chargeOutput(count: Int) {
        require(count >= 0)
        while (true) {
            val remaining = outputLeft
            if (output.compareAndSet(remaining, (remaining - count).coerceAtLeast(0L))) {
                if (remaining < count) throw BudgetExceeded(Limit.OUTPUT)
                return
            }
        }
    }
}
