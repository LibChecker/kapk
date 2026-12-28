package io.github.libchecker.kapk.binary

import io.github.libchecker.kapk.io.BinaryReader
import io.github.libchecker.kapk.io.BudgetExceeded
import io.github.libchecker.kapk.io.Limit
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal const val NO_INDEX = 0xffffffffL

/** Only requested strings are decoded. Style spans are outside the text range. */
internal class StringPool private constructor(
    private val chunk: Chunk,
    val count: Int,
    private val utf8: Boolean,
    private val stringsStart: Long,
    private val stringsEnd: Long,
    private var charsLeft: Int,
) {
    private val decoded = mutableMapOf<Int, String>()

    suspend fun optional(index: Long): String? = if (index == NO_INDEX) null else get(index)

    suspend fun get(index: Long): String {
        require(index in 0 until count.toLong()) { "Invalid string pool index $index of $count" }
        decoded[index.toInt()]?.let { return it }
        currentCoroutineContext().ensureActive()
        val offset = chunk.read(chunk.headerSize + 4 * index, 4).readU32Le()
        val start = stringsStart + offset
        require(start < stringsEnd)
        val header = chunk.read(start, minOf(4L, stringsEnd - start).toInt())
        val chars = if (utf8) header.length8() else header.length16()
        if (chars > charsLeft) throw BudgetExceeded(Limit.STRINGS)
        val bytes = if (utf8) header.length8().toLong() else 2L * chars
        val terminator = if (utf8) 1 else 2
        val body = start + header.position
        require(bytes + terminator <= stringsEnd - body)
        val input = chunk.read(body, (bytes + terminator).checkedInt())
        val text = if (utf8) {
            val encoded = input.readBytes(bytes.toInt())
            require(input.readU8() == 0)
            encoded.decodeToString(throwOnInvalidSequence = true)
        } else {
            val context = currentCoroutineContext()
            val data = CharArray(chars) { i ->
                if (i % 4096 == 0) context.ensureActive()
                input.readU16Le().toChar()
            }
            require(input.readU16Le() == 0)
            data.concatToString()
        }
        require(text.length == chars) { "String pool length mismatch" }
        charsLeft -= chars
        decoded[index.toInt()] = text
        return text
    }

    companion object {
        suspend fun read(
            chunk: Chunk,
            maxStrings: Int = 131072,
            maxChars: Int = 12 * 1024 * 1024,
        ): StringPool {
            require(chunk.type == 1 && chunk.headerSize >= 28)
            val header = chunk.read(8, 20)
            val count = header.readU32Le()
            if (count > maxStrings) throw BudgetExceeded(Limit.STRINGS)
            val styles = header.readU32Le()
            val utf8 = header.readU32Le() and 0x100 != 0L
            val start = header.readU32Le()
            val styleStart = header.readU32Le()
            require(styles <= count && start >= chunk.headerSize + (count + styles) * 4)
            val end = if (styles == 0L) chunk.size else styleStart
            require(start <= end && end <= chunk.size)
            return StringPool(chunk, count.toInt(), utf8, start, end, maxChars)
        }
    }
}

private fun BinaryReader.length8(): Int {
    val n = readU8()
    return if (n < 128) n else ((n and 127) shl 8) or readU8()
}

private fun BinaryReader.length16(): Int {
    val n = readU16Le()
    return if (n < 32768) n else ((n and 32767) shl 16) or readU16Le()
}
