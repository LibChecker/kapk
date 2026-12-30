package io.github.libchecker.kapk.zip

import io.github.libchecker.kapk.ApkEntry
import io.github.libchecker.kapk.io.BinaryReader
import io.github.libchecker.kapk.io.BoundedSource
import io.github.libchecker.kapk.io.BudgetExceeded
import io.github.libchecker.kapk.io.Limit
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

private fun ByteArray.utf8(): String? = try {
    // ASCII is already valid UTF-8. Avoid a strict decoder per ordinary ZIP path.
    decodeToString(throwOnInvalidSequence = any { it < 0 })
} catch (_: CharacterCodingException) {
    null
}

internal class ExtraFields private constructor(
    val zip64: BinaryReader?,
    private val unicode: BinaryReader?,
) {
    companion object {
        // Only records that carry data we need get a separate cursor and object.
        private val empty = ExtraFields(null, null)

        fun read(reader: BinaryReader, length: Int = reader.remaining): ExtraFields {
            require(length in 0..reader.remaining)
            val end = reader.position + length
            var zip64: BinaryReader? = null
            var unicode: BinaryReader? = null
            while (reader.position < end) {
                require(end - reader.position >= 4) { "Truncated ZIP extra field" }
                val tag = reader.readU16Le()
                val size = reader.readU16Le()
                require(size <= end - reader.position) { "ZIP extra field exceeds record" }
                when (tag) {
                    1 -> {
                        require(zip64 == null) { "Duplicate ZIP64 extra field" }
                        zip64 = reader.readWindow(size)
                    }
                    0x7075 -> {
                        require(unicode == null) { "Duplicate Unicode path" }
                        unicode = reader.readWindow(size)
                    }
                    else -> reader.skip(size)
                }
            }
            return if (zip64 == null && unicode == null) empty else ExtraFields(zip64, unicode)
        }
    }

    fun mayRename(flags: Int) = flags and 0x800 == 0 && unicode != null

    fun expand(value: Long): Long =
        if (value != MAX32) value else requireNotNull(zip64) { "Missing ZIP64 field" }.readOffsetLe()

    fun name(raw: ByteArray, flags: Int): String? {
        val path = unicode
        if (flags and 0x800 == 0 && path != null && path.remaining > 5 &&
            path.readU8() == 1 && path.readU32Le() == crc32().apply { update(raw) }.value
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
    prefixes: List<ByteArray>? = null,
    suffix: ByteArray? = null,
    visit: (ApkEntry) -> Unit,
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
        val nameStart = fields.position
        fields.skip(nameLength)
        val extra = ExtraFields.read(fields, extraLength)
        // Only sentinel fields consume a value, in this order, within the ZIP64 field.
        val uncompressedSize = extra.expand(plain)
        val compressedSize = extra.expand(compressed)
        val localOffset = extra.expand(local)
        val diskNumber = if (disk == 0xffff) requireNotNull(extra.zip64).readU32Le() else disk.toLong()
        require(diskNumber == 0L) { "Split ZIP disks are unsupported" }
        require(localOffset <= offset - 30 && compressedSize <= offset - localOffset - 30)
        // Validate framing and ZIP64 even on a miss. Only a Unicode path can
        // turn different raw bytes into a match or increase the name charge.
        fields.seek(nameStart)
        val skip = when {
            extra.mayRename(flags) -> false
            wanted != null -> nameLength != wanted.size || !fields.startsWith(wanted)
            prefixes != null && prefixes.none { it.size <= nameLength && fields.startsWith(it) } -> true
            suffix != null -> {
                val at = nameStart + nameLength - suffix.size
                at < nameStart || suffix.indices.any { fields.byteAt(at + it) != (suffix[it].toInt() and 255) }
            }
            else -> false
        }
        if (skip) {
            cursor += length
            return@repeat
        }
        val ascii = if (extra.mayRename(flags)) null else fields.readAscii(nameLength)
        val raw = if (ascii == null) fields.readBytes(nameLength) else null
        val name = ascii ?: extra.name(checkNotNull(raw), flags)
        if (name != null && name.length > nameLength) {
            namesLeft -= name.length - nameLength
            if (namesLeft < 0) throw BudgetExceeded(Limit.NAMES)
        }
        visit(ApkEntry(owner, ordinal, name, raw, flags, method, crc, compressedSize,
            uncompressedSize, localOffset, plain == MAX32 || compressed == MAX32))
        cursor += length
    }
    context.ensureActive()
    require(cursor == size) { "Central directory length mismatch" }
}
