package io.github.libchecker.kapk.dex

import io.github.libchecker.kapk.DexField
import io.github.libchecker.kapk.DexHeader
import io.github.libchecker.kapk.DexIndex
import io.github.libchecker.kapk.DexMethod
import io.github.libchecker.kapk.DexQuery
import io.github.libchecker.kapk.binary.BinaryInput
import io.github.libchecker.kapk.binary.checkedInt
import io.github.libchecker.kapk.io.BinaryReader
import io.github.libchecker.kapk.io.BudgetExceeded
import io.github.libchecker.kapk.io.Limit
import io.github.libchecker.kapk.io.checkRange
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal class DexReader(private val input: BinaryInput, private val size: Long) {
    private class Section(val count: Int, val offset: Long, val stride: Int) {
        fun at(index: Int): Long {
            require(index in 0 until count) { "Invalid DEX index $index" }
            return offset + index.toLong() * stride
        }
    }

    private lateinit var strings: Section
    private lateinit var types: Section
    private lateinit var protos: Section
    private lateinit var fields: Section
    private lateinit var methods: Section
    private lateinit var classes: Section
    private var dataStart = 0L

    suspend fun header(at: Long): DexHeader {
        currentCoroutineContext().ensureActive()
        checkRange(size, at, 112)
        val h = input.read(at, 112)
        require(h.readU32Le() == 0x0a786564L) { "Invalid DEX magic" }
        val versionText = h.readBytes(3).decodeToString()
        require(h.readU8() == 0 && versionText.all { it in '0'..'9' })
        val version = versionText.toInt()
        if (version != 35 && version !in 37..41) throw UnsupportedOperationException("DEX $versionText")
        h.skip(24)
        val length = h.readU32Le()
        val headerSize = h.readU32Le()
        require(headerSize == if (version == 41) 120L else 112L)
        require(length >= headerSize && length <= size - at && at % 4 == 0L)
        if (version == 41) {
            val container = input.read(at + 112, 8)
            require(container.readU32Le() == size && container.readU32Le() == at)
        } else {
            require(at == 0L && length == size)
        }
        if (h.readU32Le() != 0x12345678L) throw UnsupportedOperationException("Unsupported DEX byte order")
        val linkSize = h.readU32Le()
        val link = h.readU32Le()
        checkRange(size, link, linkSize)
        val map = h.readU32Le()
        require(map == 0L || (map >= at + headerSize && map <= size - 4 && map % 4 == 0L))

        fun section(stride: Int, maxCount: Int = Int.MAX_VALUE): Section {
            val count = h.readU32Le().checkedInt()
            val offset = h.readU32Le()
            require(count <= maxCount && offset % 4 == 0L)
            require(if (count == 0) offset == 0L else offset >= at + headerSize)
            checkRange(size, offset, count.toLong() * stride)
            return Section(count, offset, stride)
        }
        strings = section(4)
        types = section(4, 65535)
        protos = section(12, 65535)
        fields = section(8)
        methods = section(8)
        classes = section(32, types.count)
        val dataSize = h.readU32Le()
        val dataOffset = h.readU32Le()
        if (version < 41) {
            checkRange(size, dataOffset, dataSize)
            require(dataOffset + dataSize == size && dataOffset >= headerSize)
        }
        dataStart = if (version == 41) at + headerSize else dataOffset
        return DexHeader(
            version, at, length, strings.count, types.count, protos.count,
            fields.count, methods.count, classes.count,
        )
    }

    suspend fun index(at: Long, query: DexQuery): DexIndex {
        val header = header(at)
        val context = currentCoroutineContext()
        val textCache = mutableMapOf<Int, String>()
        val prototypeCache = mutableMapOf<Int, Pair<List<String>, String>>()
        var charsLeft = query.maxStringChars
        var recordsLeft = query.maxRecords

        fun charge(n: Int) {
            if (n > recordsLeft) throw BudgetExceeded(Limit.ENTRIES)
            recordsLeft -= n
        }

        suspend fun text(index: Int): String {
            textCache[index]?.let { return it }
            val start = input.read(strings.at(index), 4).readU32Le()
            require(start in dataStart until size)
            val length = input.read(start, minOf(5L, size - start).toInt())
            val chars = length.uleb()
            if (chars > charsLeft || chars > 1024 * 1024) throw BudgetExceeded(Limit.STRINGS)
            val body = start + length.position
            require(chars < size - body)
            val bytes = input.read(body, minOf(size - body, 3L * chars + 1).toInt())
            val value = CharArray(chars) { i ->
                if (i % 4096 == 0) context.ensureActive()
                bytes.mutfChar()
            }.concatToString()
            require(bytes.readU8() == 0) { "Unterminated DEX string" }
            charsLeft -= chars
            textCache[index] = value
            return value
        }

        suspend fun type(index: Int) = text(input.read(types.at(index), 4).readU32Le().checkedInt())

        suspend fun prototype(index: Int): Pair<List<String>, String> {
            prototypeCache[index]?.let { return it }
            val proto = input.read(protos.at(index), 12)
            strings.at(proto.readU32Le().checkedInt())
            val result = type(proto.readU32Le().checkedInt())
            val params = proto.readU32Le()
            val arguments = mutableListOf<String>()
            if (params != 0L) {
                require(params >= dataStart && params % 4 == 0L)
                val count = input.read(params, 4).readU32Le().checkedInt()
                require(count <= 65535)
                charge(count)
                val list = input.read(params + 4, 2 * count)
                repeat(count) {
                    if (it % 256 == 0) context.ensureActive()
                    arguments += type(list.readU16Le())
                }
            }
            return (arguments to result).also { prototypeCache[index] = it }
        }

        suspend fun <T> records(include: Boolean, section: Section, read: suspend (Int) -> T): List<T>? {
            if (!include) return null
            charge(section.count)
            return List(section.count) {
                if (it % 256 == 0) context.ensureActive()
                read(it)
            }
        }
        return DexIndex(
            header,
            records(query.classes, classes) { type(input.read(classes.at(it), 4).readU32Le().checkedInt()) },
            records(query.types, types) { type(it) },
            records(query.methods, methods) {
                val record = input.read(methods.at(it), 8)
                val owner = type(record.readU16Le())
                val (parameters, result) = prototype(record.readU16Le())
                DexMethod(owner, text(record.readU32Le().checkedInt()), parameters, result)
            },
            records(query.fields, fields) {
                val record = input.read(fields.at(it), 8)
                val owner = type(record.readU16Le())
                val fieldType = type(record.readU16Le())
                DexField(owner, text(record.readU32Le().checkedInt()), fieldType)
            },
            records(query.strings, strings) { text(it) },
        )
    }
}

private fun BinaryReader.uleb(): Int {
    var value = 0L
    for (shift in 0..28 step 7) {
        val b = readU8()
        value = value or ((b and 127).toLong() shl shift)
        if (b < 128) return value.checkedInt()
    }
    throw IllegalArgumentException("Invalid DEX string length")
}

// Modified UTF-8 encodes UTF-16 code units, including surrogate pairs and C0 80 for NUL.
private fun BinaryReader.mutfChar(): Char {
    fun continuation(): Int {
        val n = readU8()
        require(n in 0x80..0xbf)
        return n and 63
    }
    val first = readU8()
    val value = when (first) {
        in 1..127 -> first
        in 0xc0..0xdf -> ((first and 31) shl 6 or continuation()).also { require(it == 0 || it >= 128) }
        in 0xe0..0xef -> ((first and 15) shl 12 or (continuation() shl 6) or continuation()).also {
            require(it >= 2048)
        }
        else -> throw IllegalArgumentException("Invalid modified UTF-8")
    }
    return value.toChar()
}
