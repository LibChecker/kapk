package io.github.libchecker.kapk

/** One independent raw LZ4 block, without a frame header, dictionary or size prefix. */
object Lz4Block {
    /** Decode the complete block. The caller supplies the exact output size via [target]. */
    fun decodeInto(input: ByteArray, target: ByteArray) {
        require(input !== target)
        copy(input.size, target.size, 0, target, 0, target.size, input) { _, _ ->
            error("Unexpected refill of an in-memory block")
        }
    }

    internal fun copy(
        packedSize: Int, size: Int, skip: Int, target: ByteArray, offset: Int, count: Int,
        packed: ByteArray? = null,
        readFully: (ByteArray, Int) -> Unit,
    ) {
        require(packedSize > 0 && size >= 0)
        require(count >= 0 && skip >= 0 && skip <= size - count)
        require(offset >= 0 && offset <= target.size - count)
        val input = packed ?: ByteArray(minOf(8192, packedSize))
        var remaining = packedSize
        var cursor = 0
        var end = packed?.size ?: 0
        fun refill() {
            require(remaining > 0) { "Truncated LZ4 block" }
            if (cursor == end) {
                cursor = 0
                end = minOf(remaining, input.size)
                readFully(input, end)
            }
        }
        fun next(): Int {
            refill()
            remaining--
            return input[cursor++].toInt() and 255
        }

        // A match can overlap its source and can reach back at most 65535 bytes.
        val direct = skip == 0 && count == size && offset == 0
        val history = if (direct) target else ByteArray(minOf(size, 65536))
        val mask = if (direct) -1 else 65535
        var written = 0
        fun advance(n: Int) {
            if (!direct && written < skip + count && written + n > skip) {
                val start = maxOf(written, skip)
                val from = start and mask
                val length = minOf(written + n, skip + count) - start
                history.copyInto(target, offset + (start - skip), from, from + length)
            }
            written += n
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
            var literals = length(token ushr 4, 0)
            while (literals > 0) {
                refill()
                val to = written and mask
                val n = minOf(literals, end - cursor, history.size - to)
                input.copyInto(history, to, cursor, cursor + n)
                cursor += n
                remaining -= n
                literals -= n
                advance(n)
            }
            if (remaining == 0) {
                require(token and 15 == 0) { "Missing LZ4 match offset" }
                break
            }
            val distance = next() or (next() shl 8)
            require(distance in 1..written) { "Invalid LZ4 match distance" }
            var match = length(token and 15, 4)
            while (match > 0) {
                val from = (written - distance) and mask
                val to = written and mask
                // Only read bytes that already exist. Split either side at a ring boundary.
                val n = minOf(match, distance, history.size - maxOf(from, to))
                history.copyInto(history, to, from, from + n)
                match -= n
                advance(n)
            }
        }
        require(written == size) { "Short LZ4 output" }
    }
}
