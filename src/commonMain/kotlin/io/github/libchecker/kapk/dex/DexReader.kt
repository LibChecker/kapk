package io.github.libchecker.kapk.dex

import io.github.libchecker.kapk.DexLimits
import io.github.libchecker.kapk.DexHeader
import io.github.libchecker.kapk.DexIndex
import io.github.libchecker.kapk.DexQuery
import io.github.libchecker.kapk.binary.BinaryInput
import io.github.libchecker.kapk.binary.checkedInt
import io.github.libchecker.kapk.io.BinaryReader
import io.github.libchecker.kapk.io.checkRange
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal class DexReader(
    val input: BinaryInput,
    val size: Long,
    val physicalSize: Long = size,
) {
    class Section(val count: Int, val offset: Long, val stride: Int) {
        fun at(index: Int): Long {
            require(index in 0 until count) { "Invalid DEX index $index" }
            return offset + index.toLong() * stride
        }
    }

    lateinit var strings: Section
        private set
    lateinit var types: Section
        private set
    lateinit var protos: Section
        private set
    lateinit var fields: Section
        private set
    lateinit var methods: Section
        private set
    lateinit var classes: Section
        private set
    var dataStart = 0L
        private set
    var mapOffset = 0L
        private set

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
        require(length >= headerSize && length <= physicalSize - at && at % 4 == 0L)
        if (version == 41) {
            require(physicalSize == size)
            val container = input.read(at + 112, 8)
            require(container.readU32Le() == size && container.readU32Le() == at)
        } else {
            require(at == 0L && length == physicalSize)
        }
        if (h.readU32Le() != 0x12345678L) throw UnsupportedOperationException("Unsupported DEX byte order")
        val linkSize = h.readU32Le()
        val link = h.readU32Le()
        checkRange(size, link, linkSize)
        val map = h.readU32Le()
        mapOffset = map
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
        val limits = DexLimits(maxRecords = query.maxRecords, maxStringChars = query.maxStringChars)
        return DexAccess(this, header, limits).index(query)
    }
}

internal fun BinaryReader.uleb(): Int = unsignedLeb().checkedInt()

internal fun BinaryReader.unsignedLeb(): Long {
    val first = readU8()
    if (first < 128) return first.toLong()
    var value = (first and 127).toLong()
    for (shift in 7..28 step 7) {
        val b = readU8()
        require(shift != 28 || b <= 15) { "Invalid DEX ULEB128" }
        value = value or ((b and 127).toLong() shl shift)
        if (b < 128) return value
    }
    throw IllegalArgumentException("Invalid DEX ULEB128")
}

// Modified UTF-8 encodes UTF-16 code units, including surrogate pairs and C0 80 for NUL.
internal fun BinaryReader.mutfChar(): Char {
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
