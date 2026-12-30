package io.github.libchecker.kapk.io

/** A synchronous cursor over a fixed window. Never exposes the cache's backing array. */
internal class BinaryReader(
    private val bytes: ByteArray,
    private val start: Int = 0,
    val size: Int = bytes.size - start,
) {
    init {
        require(start >= 0 && size >= 0 && start <= bytes.size - size)
    }

    var position = 0
        private set
    val remaining get() = size - position

    fun seek(offset: Int) {
        require(offset in 0..size)
        position = offset
    }

    private fun take(count: Int): Int {
        require(count in 0..remaining) { "Read outside binary window" }
        val index = start + position
        position += count
        return index
    }

    fun skip(count: Int) {
        take(count)
    }

    fun readWindow(count: Int) = BinaryReader(bytes, take(count), count)

    /** An independent cursor that cannot expose bytes outside this view. */
    fun windowAt(offset: Int, count: Int): BinaryReader {
        require(offset >= 0 && count >= 0 && offset <= size - count)
        return BinaryReader(bytes, start + offset, count)
    }

    fun readBytes(count: Int): ByteArray {
        val index = take(count)
        return bytes.copyOfRange(index, index + count)
    }

    fun readInto(destination: ByteArray, offset: Int, count: Int) {
        val index = take(count)
        bytes.copyInto(destination, offset, index, index + count)
    }

    /** A miss leaves the cursor in place for exact code-unit decoding. */
    fun tryReadXmlUtf16(chars: Int): String? {
        require(chars in 1..remaining / 2)
        val value = decodeUtf16(bytes, start + position, chars) ?: return null
        position += 2 * chars
        return value
    }

    /** Length of a terminated ASCII string, or -1 for the strict UTF-8 / cross-window path. */
    fun asciiLength(limit: Int): Int {
        require(limit in 0..remaining)
        val at = start + position
        for (i in at until at + limit) {
            val b = bytes[i].toInt()
            if (b == 0) return i - at
            if (b < 0) return -1
        }
        return -1
    }

    /** Compare an already validated ASCII run without advancing into the next string. */
    fun startsWithAscii(prefix: String, length: Int): Boolean {
        require(length in 0..remaining)
        if (prefix.length > length) return false
        for (i in prefix.indices) if (bytes[start + position + i].toInt() != prefix[i].code) return false
        return true
    }

    fun readUtf8(count: Int): String {
        val at = take(count)
        return bytes.decodeToString(at, at + count, throwOnInvalidSequence = true)
    }

    /** A null result leaves the cursor untouched so the caller can validate non-ASCII MUTF-8. */
    fun matchesAscii(count: Int, target: String?, exact: Boolean): Boolean? {
        if (count !in 0..minOf(remaining, 4096)) return null
        val at = start + position
        for (i in at until at + count) if (bytes[i] <= 0) return null
        position += count
        if (target == null) return true
        if (count < target.length || (exact && count != target.length)) return false
        for (i in target.indices) if (bytes[at + i].toInt() != target[i].code) return false
        return true
    }

    /** Fast path for short, non-NUL ASCII runs inside MUTF-8. No cursor advance on a miss. */
    fun readAscii(count: Int): String? {
        if (count !in 0..minOf(remaining, 4096)) return null
        val at = start + position
        for (i in at until at + count) {
            if (bytes[i] <= 0) return null
        }
        position += count
        return bytes.decodeToString(at, at + count)
    }

    fun startsWith(prefix: ByteArray): Boolean {
        if (prefix.size > remaining) return false
        for (i in prefix.indices) {
            if (bytes[start + position + i] != prefix[i]) return false
        }
        return true
    }

    private fun byte(index: Int) = bytes[index].toInt() and 0xff

    fun byteAt(index: Int): Int {
        require(index in 0 until size)
        return byte(start + index)
    }

    fun readU8() = byte(take(1))

    fun readU16Le(): Int {
        val i = take(2)
        return byte(i) or (byte(i + 1) shl 8)
    }

    private fun u32(i: Int): Long {
        val bits = byte(i) or (byte(i + 1) shl 8) or (byte(i + 2) shl 16) or (byte(i + 3) shl 24)
        return bits.toLong() and 0xffffffffL
    }

    fun u32At(offset: Int): Long {
        require(offset >= 0 && offset <= size - 4)
        return u32(start + offset)
    }

    fun readU32Le() = u32(take(4))

    fun readU64Le(): ULong {
        val i = take(8)
        return u32(i).toULong() or (u32(i + 4).toULong() shl 32)
    }

    fun readOffsetLe(): Long {
        val value = readU64Le()
        require(value <= Long.MAX_VALUE.toULong()) { "Offset exceeds signed 64-bit range" }
        return value.toLong()
    }
}

internal expect fun decodeUtf16(bytes: ByteArray, start: Int, chars: Int): String?
