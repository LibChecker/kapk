package io.github.libchecker.kapk.dex

import io.github.libchecker.kapk.DexField
import io.github.libchecker.kapk.DexHeader
import io.github.libchecker.kapk.DexIndex
import io.github.libchecker.kapk.DexLimits
import io.github.libchecker.kapk.DexMethod
import io.github.libchecker.kapk.DexQuery
import io.github.libchecker.kapk.binary.checkedInt
import io.github.libchecker.kapk.binary.DexPageInput
import io.github.libchecker.kapk.io.BinaryReader
import io.github.libchecker.kapk.io.BudgetExceeded
import io.github.libchecker.kapk.io.Limit
import io.github.libchecker.kapk.io.checkRange
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Query-local state. The direct-mapped cache never scales with a file's string count. */
internal class DexAccess(val file: DexReader, val header: DexHeader, val limits: DexLimits) {
    private val cache = arrayOfNulls<String>(1024)
    private val indices = IntArray(cache.size) { -1 }
    private val prototypes = mutableMapOf<Int, Pair<List<String>, String>>()
    private var charsLeft = limits.maxStringChars
    private var recordsLeft = limits.maxRecords
    private var codeUnitsLeft = limits.maxCodeUnits

    fun chargeCodeUnits(n: Int) {
        require(n > 0)
        if (n > codeUnitsLeft) throw BudgetExceeded(Limit.CODE)
        codeUnitsLeft -= n
    }
    private val input = file.input
    var callers: CallerIndex? = null

    private val mapCounts = mutableMapOf<Int, Int>()

    suspend fun mapCount(type: Int, width: Int): Int =
        readMapCount(type, width, currentCoroutineContext()) { at, size -> input.read(at, size) }

    fun mapCount(type: Int, width: Int, bytes: BinaryReader, context: CoroutineContext): Int =
        readMapCount(type, width, context) { at, size -> bytes.windowAt(at.checkedInt(), size) }

    private inline fun readMapCount(
        type: Int,
        width: Int,
        context: CoroutineContext,
        read: (offset: Long, count: Int) -> BinaryReader,
    ): Int {
        mapCounts[type]?.let { return it }
        val map = file.mapOffset
        data(map, 4, 4)
        val count = read(map, 4).readU32Le().checkedInt()
        data(map + 4, 12L * count)
        charge(count)
        repeat(count) { i ->
            if (i % 256 == 0) context.ensureActive()
            val item = read(map + 4 + 12L * i, 12)
            if (item.readU16Le() != type) return@repeat
            item.skip(2)
            val size = item.readU32Le().checkedInt()
            checkRange(file.size, item.readU32Le(), size.toLong() * width)
            mapCounts[type] = size
            return size
        }
        return 0
    }

    fun charge(n: Int = 1) {
        require(n >= 0)
        if (n > recordsLeft) throw BudgetExceeded(Limit.ENTRIES)
        recordsLeft -= n
    }

    fun data(offset: Long, length: Long, alignment: Int = 1) {
        require(offset >= file.dataStart && offset % alignment == 0L) { "Invalid DEX data offset" }
        checkRange(file.size, offset, length)
    }

    suspend fun string(index: Int, maxChars: Int, prefix: Boolean): String? =
        decode(index, maxChars, prefix, false)

    private suspend fun decode(index: Int, maxChars: Int, prefix: Boolean, prepaid: Boolean): String? {
        require(maxChars >= 0)
        val context = currentCoroutineContext()
        context.ensureActive()
        val slot = index and (cache.size - 1)
        val validated = index >= 0 && indices[slot] == index
        if (validated) cache[slot]?.let { cached ->
            return if (prefix) cached.take(maxChars) else cached.takeIf { it.length <= maxChars }
        }
        val offset = input.read(file.strings.at(index), 4).readU32Le()
        data(offset, 2)
        val length = input.read(offset, minOf(5L, file.size - offset).toInt())
        val chars = length.uleb()
        val body = offset + length.position
        require(chars < file.size - body) { "Impossible DEX string length" }
        if (!prefix && chars > maxChars) return null
        val n = minOf(chars, maxChars)
        if (!validated && !prepaid) {
            if (n > charsLeft || n > limits.maxStringLength) throw BudgetExceeded(Limit.STRINGS)
            charsLeft -= n
        }
        val encoded = input.read(body, minOf(file.size - body, 3L * n + 1).toInt())
        val result = encoded.readAscii(n) ?: CharArray(n) { i ->
            if (i % 4096 == 0) context.ensureActive()
            encoded.mutfChar()
        }.concatToString()
        if (n == chars) {
            require(encoded.readU8() == 0) { "Unterminated DEX string" }
            if (n <= 256 && (!prepaid || validated)) {
                cache[slot] = result
                indices[slot] = index
            }
        }
        return result
    }

    suspend fun text(index: Int): String = checkNotNull(string(index, Int.MAX_VALUE, false))

    /** DEX string IDs are sorted by UTF-16 code unit, not by raw MUTF-8 byte. */
    private suspend fun compareString(index: Int, target: String): Int {
        val context = currentCoroutineContext()
        context.ensureActive()
        val slot = index and (cache.size - 1)
        if (indices[slot] == index) return (cache[slot] ?: text(index)).compareTo(target)
        val offset = input.read(file.strings.at(index), 4).readU32Le()
        data(offset, 2)
        val length = input.read(offset, minOf(5L, file.size - offset).toInt())
        val chars = length.uleb()
        val body = offset + length.position
        require(chars < file.size - body) { "Impossible DEX string length" }
        val n = minOf(target.length, chars)
        if (n > limits.maxStringLength) throw BudgetExceeded(Limit.STRINGS)
        val encoded = input.read(body, minOf(3L * n + 1, file.size - body).toInt())
        for (i in 0 until n) {
            if (i % 4096 == 0) context.ensureActive()
            if (charsLeft == 0) throw BudgetExceeded(Limit.STRINGS)
            charsLeft--
            val c = encoded.mutfChar()
            if (c != target[i]) return c.compareTo(target[i])
        }
        if (n == chars) require(encoded.readU8() == 0) { "Unterminated DEX string" }
        return chars.compareTo(target.length)
    }

    suspend fun lowerBound(prefix: String): Int {
        var low = 0
        var high = header.strings
        while (low < high) {
            val mid = (low + high) ushr 1
            if (compareString(mid, prefix) < 0) low = mid + 1 else high = mid
        }
        return low
    }

    suspend fun findString(value: String): Int? {
        var low = 0
        var high = header.strings
        while (low < high) {
            val mid = (low + high) ushr 1
            val comparison = compareString(mid, value)
            when {
                comparison < 0 -> low = mid + 1
                comparison > 0 -> high = mid
                else -> return mid
            }
        }
        return null
    }

    /** Short validated strings may occupy a cache slot before materialization.
     * Check the entire MUTF-8 string even if the first character excludes a match.
     */
    fun typeMatches(
        bytes: BinaryReader,
        typeId: Int,
        name: String?,
        exact: Boolean,
        context: CoroutineContext,
    ): Boolean {
        bytes.seek(file.types.at(typeId).checkedInt())
        val index = bytes.readU32Le().checkedInt()
        return stringMatches(bytes, index, name, exact, context)
    }

    fun stringMatches(
        bytes: BinaryReader,
        index: Int,
        name: String?,
        exact: Boolean,
        context: CoroutineContext,
    ): Boolean {
        val slot = index and (cache.size - 1)
        val validated = indices[slot] == index
        if (validated) cache[slot]?.let {
            return name == null || (if (exact) it == name else it.startsWith(name))
        }
        bytes.seek(file.strings.at(index).checkedInt())
        val offset = bytes.readU32Le()
        data(offset, 2)
        bytes.seek(offset.checkedInt())
        val count = bytes.uleb()
        require(count < bytes.remaining) { "Impossible DEX string length" }
        if (!validated) {
            if (count > charsLeft || count > limits.maxStringLength) throw BudgetExceeded(Limit.STRINGS)
            charsLeft -= count
        }
        context.ensureActive()
        val match = bytes.matchesAscii(count, name, exact) ?: run {
            val length = name?.length ?: 0
            var matches = if (exact) count == length else count >= length
            for (i in 0 until count) {
                if (i % 4096 == 0) context.ensureActive()
                val c = bytes.mutfChar()
                if (name != null && i < length && c != name[i]) matches = false
            }
            matches
        }
        require(bytes.readU8() == 0) { "Unterminated DEX string" }
        if (count <= 256) {
            indices[slot] = index
            cache[slot] = if (match && exact) name else null
        }
        return match
    }

    /** Called only for the class owner validated by this projection. Its cache slot may have
     * been evicted while decoding the requested elements. Do not charge the same access twice.
     */
    suspend fun materializeOwner(index: Int): String {
        val id = input.read(file.types.at(index), 4).readU32Le().checkedInt()
        return checkNotNull(decode(id, Int.MAX_VALUE, false, true))
    }

    suspend fun type(index: Int) = text(input.read(file.types.at(index), 4).readU32Le().checkedInt())

    suspend fun descriptor(input: DexPageInput, ordinal: Int): String {
        val owner = input.cursor(0, file.classes.at(ordinal), 4).readU32Le().checkedInt()
        val id = input.cursor(1, file.types.at(owner), 4).readU32Le().checkedInt()
        val slot = id and (cache.size - 1)
        if (indices[slot] == id) return cache[slot] ?: text(id)
        val offset = input.cursor(2, file.strings.at(id), 4).readU32Le()
        data(offset, 2)
        val bytes = input.cursor(3, offset, minOf(5L, file.size - offset).toInt())
        val count = bytes.uleb()
        if (count >= bytes.remaining || count > 256) return text(id)
        if (count > charsLeft || count > limits.maxStringLength) throw BudgetExceeded(Limit.STRINGS)
        val result = bytes.readAscii(count) ?: return text(id)
        charsLeft -= count
        require(bytes.readU8() == 0) { "Unterminated DEX string" }
        cache[slot] = result
        indices[slot] = id
        return result
    }

    suspend fun classDef(index: Int): BinaryReader = input.read(file.classes.at(index), 32)

    suspend fun prototype(index: Int): Pair<List<String>, String> {
        prototypes[index]?.let { return it }
        val proto = input.read(file.protos.at(index), 12)
        file.strings.at(proto.readU32Le().checkedInt())
        val result = type(proto.readU32Le().checkedInt())
        val params = proto.readU32Le()
        val arguments = mutableListOf<String>()
        if (params != 0L) {
            data(params, 4, 4)
            val count = input.read(params, 4).readU32Le().checkedInt()
            require(count <= 65535)
            charge(count)
            val list = input.read(params + 4, 2 * count)
            val context = currentCoroutineContext()
            repeat(count) {
                if (it % 256 == 0) context.ensureActive()
                arguments += type(list.readU16Le())
            }
        }
        return (arguments to result).also { prototypes[index] = it }
    }

    suspend fun method(index: Int): DexMethod {
        val record = input.read(file.methods.at(index), 8)
        val owner = type(record.readU16Le())
        val (parameters, result) = prototype(record.readU16Le())
        return DexMethod(owner, text(record.readU32Le().checkedInt()), parameters, result)
    }

    suspend fun field(index: Int): DexField {
        val record = input.read(file.fields.at(index), 8)
        val owner = type(record.readU16Le())
        val type = type(record.readU16Le())
        return DexField(owner, text(record.readU32Le().checkedInt()), type)
    }

    suspend fun index(query: DexQuery): DexIndex {
        val context = currentCoroutineContext()
        suspend fun <T> records(include: Boolean, section: DexReader.Section, read: suspend (Int) -> T): List<T>? {
            if (!include) return null
            charge(section.count)
            return List(section.count) {
                if (it % 256 == 0) context.ensureActive()
                read(it)
            }
        }
        return DexIndex(
            header,
            records(query.classes, file.classes) { type(classDef(it).readU32Le().checkedInt()) },
            records(query.types, file.types, ::type),
            records(query.methods, file.methods, ::method),
            records(query.fields, file.fields, ::field),
            records(query.strings, file.strings, ::text),
        )
    }
}
