package io.github.libchecker.kapk

/** One independent raw LZ4 block, without a frame header, dictionary or size prefix. */
object Lz4Block {
    /** Decode the complete block. The caller supplies the exact output size via [target]. */
    fun decodeInto(input: ByteArray, target: ByteArray) {
        require(input !== target)
        var at = 0
        copy(input.size, target.size, 0, target, 0, target.size) { bytes, length ->
            input.copyInto(bytes, 0, at, at + length)
            at += length
        }
    }

    internal fun copy(
        packedSize: Int, size: Int, skip: Int, target: ByteArray, offset: Int, count: Int,
        readFully: (ByteArray, Int) -> Unit,
    ) {
        require(packedSize > 0 && size >= 0)
        require(count >= 0 && skip >= 0 && skip <= size - count)
        require(offset >= 0 && offset <= target.size - count)
        val input = ByteArray(minOf(8192, packedSize))
        var remaining = packedSize
        var cursor = 0
        var end = 0
        fun next(): Int {
            require(remaining > 0) { "Truncated LZ4 block" }
            if (cursor == end) {
                cursor = 0
                end = minOf(remaining, input.size)
                readFully(input, end)
            }
            remaining--
            return input[cursor++].toInt() and 255
        }

        // A match can overlap its source and can reach back at most 65535 bytes.
        val history = ByteArray(minOf(size, 65536))
        var written = 0
        fun emit(byte: Byte) {
            history[written and 65535] = byte
            if (written >= skip && written - skip < count) target[offset + (written - skip)] = byte
            written++
        }
        fun length(nibble: Int, base: Int): Int {
            val limit = size - written
            var n = base + nibble
            require(n <= limit) { "LZ4 output exceeds declared size" }
            if (nibble == 15) {
                do {
                    val extra = next()
                    require(extra <= limit - n) { "LZ4 output exceeds declared size" }
                    n += extra
                } while (extra == 255)
            }
            return n
        }
        while (true) {
            val token = next()
            repeat(length(token ushr 4, 0)) { emit(next().toByte()) }
            if (remaining == 0) {
                require(token and 15 == 0) { "Missing LZ4 match offset" }
                break
            }
            val distance = next() or (next() shl 8)
            require(distance in 1..written) { "Invalid LZ4 match distance" }
            repeat(length(token and 15, 4)) { emit(history[(written - distance) and 65535]) }
        }
        require(written == size) { "Short LZ4 output" }
    }
}
