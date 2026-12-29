package io.github.libchecker.kapk.binary

import io.github.libchecker.kapk.XmlName
import io.github.libchecker.kapk.io.BinaryReader
import io.github.libchecker.kapk.io.BudgetExceeded
import io.github.libchecker.kapk.io.Limit
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal const val NO_INDEX = 0xffffffffL

/** Pool offsets and encodings are identical in resident binary XML and paged resource tables. */
private class PoolLayout(
    header: BinaryReader,
    private val headerSize: Int,
    size: Long,
    maxStrings: Int,
    private var charsLeft: Int,
) {
    val count: Int
    private val utf8: Boolean
    private val stringsStart: Long
    private val stringsEnd: Long
    private val styles: Int

    init {
        require(headerSize >= 28)
        val entries = header.readU32Le()
        if (entries > maxStrings) throw BudgetExceeded(Limit.STRINGS)
        count = entries.toInt()
        styles = header.readU32Le().checkedInt()
        utf8 = header.readU32Le() and 0x100 != 0L
        stringsStart = header.readU32Le()
        val styleStart = header.readU32Le()
        require(styles <= entries && stringsStart >= headerSize + (entries + styles) * 4)
        stringsEnd = if (styles == 0) size else styleStart
        require(stringsStart <= stringsEnd && stringsEnd <= size)
    }

    /** Check unselected XML strings and style offsets without allocating their decoded text. */
    fun checkBounds(chunk: BinaryReader, checkCancelled: () -> Unit) {
        var remaining = 24L * 1024 * 1024
        repeat(count) { i ->
            if (i % 256 == 0) checkCancelled()
            val start = stringsStart + chunk.u32At(headerSize + i * 4)
            require(start < stringsEnd)
            chunk.seek(start.toInt())
            val bytes = if (utf8) {
                chunk.length8()
                chunk.length8().toLong()
            } else 2L * chunk.length16()
            val terminator = if (utf8) 1 else 2
            require(bytes + terminator <= stringsEnd - chunk.position)
            chunk.skip(bytes.toInt())
            remaining -= chunk.position - start
            if (remaining < 0) throw BudgetExceeded(Limit.STRINGS)
            require((if (utf8) chunk.readU8() else chunk.readU16Le()) == 0)
        }
        var spans = 0
        repeat(styles) { i ->
            if (i % 256 == 0) checkCancelled()
            val offset = chunk.u32At(headerSize + (count + i) * 4)
            if (offset == NO_INDEX) return@repeat
            chunk.seek((stringsEnd + offset).checkedInt())
            while (true) {
                val name = chunk.readU32Le()
                if (name == NO_INDEX) break
                require(name < count)
                if (++spans > 131072) throw BudgetExceeded(Limit.NODES)
                if (spans % 256 == 0) checkCancelled()
                chunk.skip(8)
            }
        }
    }

    inline fun decode(
        index: Int, checkCancelled: () -> Unit, xml: Boolean = false, read: (Long, Int) -> BinaryReader,
    ): String {
        val offset = read(headerSize + 4L * index, 4).readU32Le()
        val start = stringsStart + offset
        require(start < stringsEnd)
        val header = read(start, minOf(4L, stringsEnd - start).toInt())
        val before = header.position
        val chars = if (utf8) header.length8() else header.length16()
        if (chars > charsLeft) throw BudgetExceeded(Limit.STRINGS)
        val bytes = if (utf8) header.length8().toLong() else 2L * chars
        val terminator = if (utf8) 1 else 2
        val body = start + (header.position - before)
        require(bytes + terminator <= stringsEnd - body)
        val input = read(body, (bytes + terminator).checkedInt())
        val text = if (utf8) {
            val value = input.readUtf8(bytes.toInt())
            require(input.readU8() == 0)
            value
        } else {
            if (chars > 0) checkCancelled()
            val fast = if (xml && chars in 1..4096) input.tryReadXmlUtf16(chars) else null
            val value = fast ?: CharArray(chars) { i ->
                if (i > 0 && i % 4096 == 0) checkCancelled()
                input.readU16Le().toChar()
            }.concatToString()
            require(input.readU16Le() == 0)
            value
        }
        require(text.length == chars) { "String pool length mismatch" }
        charsLeft -= chars
        return text
    }
}

/** XML already resides in memory. Keep lookups synchronous and avoid boxing every pool index. */
internal class XmlStringPool(
    private val chunk: BinaryReader,
    headerSize: Int,
    private val checkCancelled: () -> Unit,
) {
    private val layout = PoolLayout(chunk.windowAt(8, 20), headerSize, chunk.size.toLong(), 131072, 12 * 1024 * 1024)
    val count get() = layout.count
    private val decoded = arrayOfNulls<String>(count)
    // Attribute and element names repeat often. Bound the cache independently of pool size.
    private val names = arrayOfNulls<XmlName>(64)

    fun name(namespace: String?, index: Long): XmlName {
        val local = get(index)
        val slot = index.toInt() and (names.size - 1)
        val previous = names[slot]
        if (previous != null && previous.local == local && previous.namespace == namespace) return previous
        return XmlName(namespace, local).also { names[slot] = it }
    }

    fun checkBounds() = layout.checkBounds(chunk, checkCancelled)

    fun optional(index: Long): String? = if (index == NO_INDEX) null else get(index)

    fun get(index: Long): String {
        require(index in 0 until count.toLong()) { "Invalid string pool index $index of $count" }
        val i = index.toInt()
        return decoded[i] ?: layout.decode(i, checkCancelled, xml = true) { offset, size ->
            // Share the resident cursor. Keep a short length header at the style
            // boundary fenced in just as tightly as the paged decoder.
            if (size < 4) chunk.windowAt(offset.checkedInt(), size)
            else chunk.apply { seek(offset.checkedInt()) }
        }.also { decoded[i] = it }
    }
}

/** Resource tables can contain millions of strings. Retain only requested values. */
internal class StringPool private constructor(private val chunk: Chunk, private val layout: PoolLayout) {
    val count get() = layout.count
    private val decoded = mutableMapOf<Int, String>()

    suspend fun optional(index: Long): String? = if (index == NO_INDEX) null else get(index)

    suspend fun get(index: Long): String {
        require(index in 0 until count.toLong()) { "Invalid string pool index $index of $count" }
        val i = index.toInt()
        decoded[i]?.let { return it }
        val context = currentCoroutineContext()
        context.ensureActive()
        return layout.decode(i, { context.ensureActive() }) { offset, size ->
            chunk.read(offset, size)
        }.also { decoded[i] = it }
    }

    companion object {
        suspend fun read(
            chunk: Chunk,
            maxStrings: Int = 131072,
            maxChars: Int = 12 * 1024 * 1024,
        ): StringPool {
            require(chunk.type == 1 && chunk.headerSize >= 28)
            return StringPool(chunk, PoolLayout(chunk.read(8, 20), chunk.headerSize, chunk.size, maxStrings, maxChars))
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
