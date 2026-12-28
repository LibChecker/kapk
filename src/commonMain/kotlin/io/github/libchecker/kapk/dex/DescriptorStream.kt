package io.github.libchecker.kapk.dex

import io.github.libchecker.kapk.DexFile
import io.github.libchecker.kapk.DexFileVisit
import io.github.libchecker.kapk.DexLimits
import io.github.libchecker.kapk.binary.BinaryInput
import io.github.libchecker.kapk.binary.checkedInt
import io.github.libchecker.kapk.io.BinaryReader
import io.github.libchecker.kapk.io.BudgetExceeded
import io.github.libchecker.kapk.io.Limit
import io.github.libchecker.kapk.io.checkRange
import io.github.libchecker.kapk.userCallback
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Valid until the next request. The last block can be shorter than its storage. */
internal class DescriptorBlock(val bytes: ByteArray, val length: Int = bytes.size)

/**
 * Read the string/type ID tables and project just the class descriptor offsets.
 * Sorting (offset, class ordinal) lets the inflater move strictly forward.
 */
internal class DescriptorStream(
    private val size: Long,
    private val limits: DexLimits,
    private val tableBudget: Int,
    private val nextBlock: suspend () -> DescriptorBlock,
) : BinaryInput {
    private var buffer = byteArrayOf()
    private var blockLength = 0
    private var start = 0L
    private var position = 0L
    private var charsLeft = limits.maxStringChars
    private var scratch = ByteArray(128)

    private suspend fun seek(at: Long) {
        if (at < position) throw UnsupportedOperationException("DEX requires random access")
        require(at < size)
        while (at - start >= blockLength) {
            currentCoroutineContext().ensureActive()
            start += blockLength
            val block = nextBlock()
            require(block.length in 1..block.bytes.size) { "Truncated DEX stream" }
            buffer = block.bytes
            blockLength = block.length
        }
        position = at
    }

    override suspend fun read(offset: Long, count: Int): BinaryReader {
        checkRange(size, offset, count.toLong())
        seek(offset)
        val local = (offset - start).toInt()
        // DexReader keeps the initial header alive while reading the DEX 041 extension.
        // Table windows are consumed synchronously before the next block can overwrite them.
        if (offset != 0L && count <= blockLength - local) {
            position += count
            return BinaryReader(buffer, local, count)
        }
        val bytes = ByteArray(count)
        var used = 0
        while (used < count) {
            seek(offset + used)
            val from = (position - start).toInt()
            val n = minOf(blockLength - from, count - used)
            buffer.copyInto(bytes, used, from, from + n)
            used += n
        }
        position = offset + count
        return BinaryReader(bytes)
    }

    private suspend fun readIds(section: DexReader.Section): IntArray {
        val result = IntArray(section.count)
        var offset = 0
        while (offset < result.size) {
            val n = minOf(2048, result.size - offset)
            val data = read(section.at(offset), n * 4)
            repeat(n) { result[offset++] = data.readU32Le().toInt() }
        }
        return result
    }

    private suspend fun string(at: Long, end: Long): String {
        // A raw zero terminates MUTF-8, including when the decoded value contains U+0000.
        seek(at)
        val local = (at - start).toInt()
        val available = minOf(blockLength.toLong() - local, end - at).toInt()
        if (available >= 5) {
            val cursor = BinaryReader(buffer, local, available)
            val length = cursor.uleb()
            if (length > charsLeft || length > limits.maxStringLength) throw BudgetExceeded(Limit.STRINGS)
            if (length < cursor.remaining) {
                val ascii = cursor.readAscii(length)
                if (ascii != null) {
                    require(cursor.readU8() == 0) { "Unterminated DEX descriptor" }
                    charsLeft -= length
                    position += cursor.position
                    return ascii
                }
            }
        }
        var chars = 0L
        for (shift in 0..28 step 7) {
            require(position < end)
            seek(position)
            val b = buffer[(position++ - start).toInt()].toInt() and 255
            require(shift != 28 || b <= 15)
            chars = chars or ((b and 127).toLong() shl shift)
            if (b < 128) break
        }
        require(chars < end - position)
        if (chars > charsLeft || chars > limits.maxStringLength) throw BudgetExceeded(Limit.STRINGS)
        charsLeft -= chars.toInt()
        val cap = minOf(3 * chars, end - position - 1).checkedInt()
        var used = 0
        while (true) {
            require(position < end)
            seek(position)
            val from = (position - start).toInt()
            val until = minOf(blockLength.toLong(), end - start).toInt()
            var to = from
            while (to < until && buffer[to] != 0.toByte()) to++
            val n = to - from
            require(n <= cap - used) { "Invalid DEX string length" }
            if (scratch.size < used + n) scratch = scratch.copyOf(maxOf(used + n, minOf(cap, scratch.size * 2)))
            buffer.copyInto(scratch, used, from, to)
            position += n
            used += n
            if (to < until) {
                position++
                break
            }
        }
        val encoded = BinaryReader(scratch, 0, used)
        val context = currentCoroutineContext()
        val result = CharArray(chars.toInt()) { i ->
            if (i % 4096 == 0) context.ensureActive()
            encoded.mutfChar()
        }
        require(encoded.remaining == 0)
        return result.concatToString()
    }

    suspend fun visit(path: String, emit: (DexFile, Int, String) -> DexFileVisit): Boolean {
        val dex = DexReader(this, size)
        val header = dex.header(0)
        if (header.fileSize != size) throw UnsupportedOperationException("Multi-header DEX needs random access")
        if (header.classes == 0) return true
        if (header.classes > limits.maxRecords ||
            4L * header.strings + 4L * header.types + 8L * header.classes > tableBudget
        ) throw BudgetExceeded(Limit.INDEX)
        val strings = readIds(dex.strings)
        val types = readIds(dex.types)
        val ordered = LongArray(header.classes)
        var ordinal = 0
        val context = currentCoroutineContext()
        while (ordinal < header.classes) {
            context.ensureActive()
            val n = minOf(256, header.classes - ordinal)
            val data = read(dex.classes.at(ordinal), 32 * n)
            repeat(n) {
                val type = data.readU32Le().checkedInt()
                require(type in types.indices)
                val id = types[type]
                require(id in strings.indices)
                val offset = strings[id].toLong() and 0xffffffffL
                require(offset in dex.dataStart until size)
                ordered[ordinal] = (offset shl 16) or ordinal.toLong()
                ordinal++
                data.skip(28)
            }
        }
        ordered.sort()
        val file = DexFile(path, header)
        for (i in ordered.indices) {
            context.ensureActive()
            val next = if (i == ordered.lastIndex) size else ordered[i + 1] ushr 16
            val text = string(ordered[i] ushr 16, next)
            val index = ordered[i].toInt() and 0xffff
            if (userCallback { emit(file, index, text) } == DexFileVisit.STOP) return false
        }
        return true
    }
}
