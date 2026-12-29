package io.github.libchecker.kapk.dex

import io.github.libchecker.kapk.binary.MemoryInput
import io.github.libchecker.kapk.binary.checkedInt
import io.github.libchecker.kapk.io.BinaryReader
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Sequential cursor for variable-width DEX data. Refills cannot escape the physical file. */
internal class DexCursor(private val dex: DexAccess, start: Long) {
    var buffer: BinaryReader
        private set
    private var next = start
    val position get() = next - buffer.remaining

    init {
        dex.data(start, 1)
        val input = dex.file.input
        if (input is MemoryInput) {
            buffer = input.cursor()
            buffer.seek(start.checkedInt())
            next = dex.file.size
        } else {
            buffer = BinaryReader(byteArrayOf())
        }
    }

    internal suspend fun refill() {
        currentCoroutineContext().ensureActive()
        val start = position
        require(start < dex.file.size) { "Truncated DEX item" }
        val count = minOf(256L, dex.file.size - start).toInt()
        buffer = dex.file.input.read(start, count)
        next = start + count
    }

    fun advanceTo(offset: Int) {
        val count = offset - position
        require(count >= 0)
        if (count <= buffer.remaining) {
            buffer.skip(count.toInt())
        } else {
            buffer.seek(buffer.size)
            next = offset.toLong()
        }
    }

    suspend fun byte(): Int {
        if (buffer.remaining == 0) refill()
        return buffer.readU8()
    }

    suspend fun index(): Int {
        if (buffer.remaining < 5) refill()
        return buffer.uleb()
    }
}
