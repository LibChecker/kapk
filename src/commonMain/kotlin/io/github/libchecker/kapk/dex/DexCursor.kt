package io.github.libchecker.kapk.dex

import io.github.libchecker.kapk.binary.checkedInt
import io.github.libchecker.kapk.io.BinaryReader
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Sequential cursor for variable-width DEX data. Refills cannot escape the physical file. */
internal class DexCursor(private val dex: DexAccess, start: Long) {
    private var window = BinaryReader(byteArrayOf())
    private var next = start
    val position get() = next - window.remaining

    init {
        dex.data(start, 1)
    }

    suspend fun byte(): Int {
        if (window.remaining == 0) {
            currentCoroutineContext().ensureActive()
            require(next < dex.file.size) { "Truncated DEX item" }
            val count = minOf(256L, dex.file.size - next).toInt()
            window = dex.file.input.read(next, count)
            next += count
        }
        return window.readU8()
    }

    suspend fun unsigned(): Long {
        var n = 0L
        for (shift in 0..28 step 7) {
            val b = byte()
            require(shift != 28 || b <= 15) { "Invalid DEX ULEB128" }
            n = n or ((b and 127).toLong() shl shift)
            if (b < 128) return n
        }
        throw IllegalArgumentException("Invalid DEX ULEB128")
    }

    suspend fun index(): Int = unsigned().checkedInt()
}
