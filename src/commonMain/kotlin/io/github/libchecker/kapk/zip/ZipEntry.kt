package io.github.libchecker.kapk.zip

import io.github.libchecker.kapk.io.BinaryReader
import io.github.libchecker.kapk.io.BoundedSource
import io.github.libchecker.kapk.io.BudgetExceeded
import io.github.libchecker.kapk.io.Limit
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** A null name means the original bytes could not be decoded reliably. */
internal class ZipEntry(
    internal val owner: Any,
    val ordinal: Int,
    val name: String?,
    private val originalName: ByteArray,
    val flags: Int,
    val method: Int,
    val crc32: Long,
    val compressedSize: Long,
    val size: Long,
    val localHeaderOffset: Long,
    internal val wideDescriptor: Boolean,
) {
    fun rawName() = originalName.copyOf()
    internal fun matches(bytes: ByteArray) = originalName.contentEquals(bytes)
}

private fun ByteArray.utf8(): String? = try {
    decodeToString(throwOnInvalidSequence = true)
} catch (_: CharacterCodingException) {
    null
}

internal class ExtraFields(reader: BinaryReader) {
    var zip64: BinaryReader? = null
        private set
    private var unicode: BinaryReader? = null

    init {
        while (reader.remaining != 0) {
            val tag = reader.readU16Le()
            val data = reader.readWindow(reader.readU16Le())
            when (tag) {
                1 -> {
                    require(zip64 == null) { "Duplicate ZIP64 extra field" }
                    zip64 = data
                }
                0x7075 -> {
                    require(unicode == null) { "Duplicate Unicode path" }
                    unicode = data
                }
            }
        }
    }

    fun expand(value: Long): Long =
        if (value != MAX32) value else requireNotNull(zip64) { "Missing ZIP64 field" }.readOffsetLe()

    fun name(raw: ByteArray, flags: Int): String? {
        val path = unicode
        if (flags and 0x800 == 0 && path != null && path.remaining > 5 &&
            path.readU8() == 1 && path.readU32Le() == Crc32().apply { update(raw) }.value
        ) {
            path.readBytes(path.remaining).utf8()?.let { return it }
        }
        return raw.utf8()
    }
}

internal suspend fun ZipDirectory.scan(
    source: BoundedSource,
    owner: Any,
    maxNameBytes: Long,
    wanted: ByteArray? = null,
    visit: (ZipEntry) -> Unit,
) {
    val directory = source.slice(offset, size)
    val context = currentCoroutineContext()
    var cursor = 0L
    var windowStart = 0L
    var window = BinaryReader(byteArrayOf())
    var namesLeft = maxNameBytes
    repeat(count.toInt()) { ordinal ->
        if (ordinal % 128 == 0) context.ensureActive()
        // Decode consecutive headers synchronously. Refill only at a window boundary.
        if (cursor - windowStart > window.size - 46) {
            windowStart = cursor
            window = directory.field(cursor, maxOf(46, directory.bytesInPage(cursor)))
        }
        val header = window
        header.seek((cursor - windowStart).toInt())
        require(header.readU32Le() == 0x02014b50L) { "Invalid central header at $cursor" }
        header.skip(4)
        val flags = header.readU16Le()
        val method = header.readU16Le()
        header.skip(4)
        val crc = header.readU32Le()
        val compressed = header.readU32Le()
        val plain = header.readU32Le()
        val nameLength = header.readU16Le()
        val extraLength = header.readU16Le()
        val commentLength = header.readU16Le()
        val disk = header.readU16Le()
        header.skip(6)
        val local = header.readU32Le()
        cursor += 46
        val length = nameLength + extraLength + commentLength
        require(nameLength > 0 && length <= size - cursor)
        if (nameLength > namesLeft) throw BudgetExceeded(Limit.NAMES)
        namesLeft -= nameLength
        if (wanted != null && extraLength == 0) {
            require(local != MAX32 && plain != MAX32 && compressed != MAX32 && disk == 0)
            require(local <= offset - 30 && compressed <= offset - local - 30)
            if (nameLength != wanted.size || (header.remaining >= nameLength && !header.startsWith(wanted))) {
                cursor += length
                return@repeat
            }
        }
        val fields = if (header.remaining >= nameLength + extraLength) header
        else directory.field(cursor, nameLength + extraLength)
        val raw = fields.readBytes(nameLength)
        val extra = ExtraFields(fields.readWindow(extraLength))
        // Only sentinel fields consume a value, in this order, within the ZIP64 field.
        val uncompressedSize = extra.expand(plain)
        val compressedSize = extra.expand(compressed)
        val localOffset = extra.expand(local)
        val diskNumber = if (disk == 0xffff) requireNotNull(extra.zip64).readU32Le() else disk.toLong()
        require(diskNumber == 0L) { "Split ZIP disks are unsupported" }
        require(localOffset <= offset - 30 && compressedSize <= offset - localOffset - 30)
        val name = extra.name(raw, flags)
        if (name != null && name.length > nameLength) {
            namesLeft -= name.length - nameLength
            if (namesLeft < 0) throw BudgetExceeded(Limit.NAMES)
        }
        visit(ZipEntry(owner, ordinal, name, raw, flags, method, crc, compressedSize,
            uncompressedSize, localOffset, plain == MAX32 || compressed == MAX32))
        cursor += length
    }
    context.ensureActive()
    require(cursor == size) { "Central directory length mismatch" }
}
