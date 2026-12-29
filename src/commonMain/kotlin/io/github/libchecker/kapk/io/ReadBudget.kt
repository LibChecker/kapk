package io.github.libchecker.kapk.io

import kotlinx.coroutines.sync.Mutex

internal enum class Limit { INPUT, OUTPUT, WINDOW, DEPTH, ENTRIES, NAMES, STRINGS, NODES, CODE, INDEX }

internal class BudgetExceeded(val limit: Limit) : Exception("Read limit exceeded: $limit")

/** One budget per read session. Counters are updated under the session lock. */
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
        if (count > outputLeft) return false
        chargeOutput(count)
        return true
    }

    fun releaseOutput(unused: Int) {
        require(unused >= 0)
        outputLeft += unused
    }

    var inputLeft = inputBytes
        private set
    var outputLeft = outputBytes
        private set

    fun reserveInput(count: Long) {
        require(count >= 0)
        if (count > inputLeft) throw BudgetExceeded(Limit.INPUT)
        inputLeft -= count
    }

    fun chargeOutput(count: Int) {
        require(count >= 0)
        if (count > outputLeft) {
            outputLeft = 0
            throw BudgetExceeded(Limit.OUTPUT)
        }
        outputLeft -= count
    }
}
