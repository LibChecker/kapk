package io.github.libchecker.kapk.dex

import io.github.libchecker.kapk.DexAnnotation
import io.github.libchecker.kapk.DexAnnotationQuery
import io.github.libchecker.kapk.DexAnnotationSite
import io.github.libchecker.kapk.DexReferenceKind
import io.github.libchecker.kapk.DexValue
import io.github.libchecker.kapk.DexVisibility
import io.github.libchecker.kapk.binary.checkedInt
import io.github.libchecker.kapk.io.BudgetExceeded
import io.github.libchecker.kapk.io.Limit
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal class AnnotationReader(private val dex: DexAccess, private val query: DexAnnotationQuery) {
    private val input = dex.file.input

    suspend fun visit(emit: (DexAnnotation) -> Unit) {
        if (query.sites.isEmpty() || query.types?.isEmpty() == true) return
        val context = currentCoroutineContext()
        for (i in 0 until dex.header.classes) {
            if (i % 128 == 0) context.ensureActive()
            dex.charge()
            val definition = dex.classDef(i)
            definition.seek(20)
            val directory = definition.readU32Le()
            if (directory == 0L) continue
            definition.seek(0)
            val owner = dex.type(definition.readU32Le().checkedInt())
            if (query.owners != null && owner !in query.owners) continue
            dex.data(directory, 16, 4)
            val header = input.read(directory, 16)
            val classSet = header.readU32Le()
            val fields = header.readU32Le().checkedInt()
            val methods = header.readU32Le().checkedInt()
            val params = header.readU32Le().checkedInt()
            require(fields <= dex.header.fields && methods <= dex.header.methods && params <= dex.header.methods)
            var cursor = directory + 16
            dex.data(cursor, 8L * (fields.toLong() + methods + params), 4)
            if (DexAnnotationSite.CLASS in query.sites && classSet != 0L) {
                readSet(classSet, owner, DexAnnotationSite.CLASS, null, null, emit)
            }
            suspend fun members(site: DexAnnotationSite, count: Int) {
                val start = cursor
                cursor += count * 8L
                if (site !in query.sites) return
                dex.charge(count)
                var previous = -1
                repeat(count) { i ->
                    context.ensureActive()
                    val item = input.read(start + i * 8L, 8)
                    val id = item.readU32Le().checkedInt()
                    require(id > previous)
                    previous = id
                    val offset = item.readU32Le()
                    if (site == DexAnnotationSite.FIELD) dex.file.fields.at(id) else dex.file.methods.at(id)
                    if (site != DexAnnotationSite.PARAMETER) {
                        readSet(offset, owner, site, id, null, emit)
                    } else {
                        val n = listCount(offset)
                        require(n == dex.method(id).parameters.size)
                        repeat(n) { parameter ->
                            val set = input.read(offset + 4L + parameter * 4L, 4).readU32Le()
                            if (set != 0L) readSet(set, owner, site, id, parameter, emit)
                        }
                    }
                }
            }
            members(DexAnnotationSite.FIELD, fields)
            members(DexAnnotationSite.METHOD, methods)
            members(DexAnnotationSite.PARAMETER, params)
        }
    }

    private suspend fun listCount(offset: Long): Int {
        dex.data(offset, 4, 4)
        val count = input.read(offset, 4).readU32Le().checkedInt()
        dex.data(offset + 4, count * 4L)
        dex.charge(count)
        return count
    }

    private suspend fun readSet(
        at: Long,
        owner: String,
        site: DexAnnotationSite,
        member: Int?,
        parameter: Int?,
        emit: (DexAnnotation) -> Unit,
    ) {
        var previous = -1
        repeat(listCount(at)) { i ->
            val item = input.read(at + 4 + 4L * i, 4).readU32Le()
            val cursor = DexCursor(dex, item)
            val visibility = cursor.byte()
            require(visibility in 0..2)
            val typeIndex = cursor.index()
            require(typeIndex > previous)
            previous = typeIndex
            val type = dex.type(typeIndex)
            if (query.types != null && type !in query.types) return@repeat
            val fields = EncodedValues(dex, cursor).elements(0, query.elements, true)
            emit(DexAnnotation(owner, site, member, parameter, DexVisibility.entries[visibility], type, fields))
        }
    }
}

internal class EncodedValues(private val dex: DexAccess, private val cursor: DexCursor) {
    suspend fun elements(depth: Int, names: Set<String>?, keep: Boolean): Map<String, DexValue> {
        val count = cursor.index()
        require(count <= dex.header.strings)
        dex.charge(count)
        val result = mutableMapOf<String, DexValue>()
        var previous = -1
        repeat(count) {
            val index = cursor.index()
            require(index > previous)
            previous = index
            dex.file.strings.at(index)
            val name = if (keep) dex.text(index) else null
            val selected = name != null && (names == null || name in names)
            val value = value(depth, selected)
            if (selected) result[checkNotNull(name)] = checkNotNull(value)
        }
        return result
    }

    /** Skipped values still consume their encoded widths and the same nesting/work budgets. */
    suspend fun value(depth: Int = 0, keep: Boolean = true): DexValue? {
        if (depth > dex.limits.maxValueDepth) throw BudgetExceeded(Limit.DEPTH)
        dex.charge()
        val header = cursor.byte()
        val kind = header and 31
        val arg = header ushr 5
        if (kind == 0x1f) {
            require(arg <= 1)
            return if (keep) DexValue.BooleanValue(arg == 1) else null
        }
        if (kind in 0x1c..0x1e) {
            require(arg == 0)
            if (kind == 0x1e) return if (keep) DexValue.Null else null
            if (kind == 0x1d) {
                val type = cursor.index()
                dex.file.types.at(type)
                val elements = elements(depth + 1, null, keep)
                return if (keep) DexValue.AnnotationValue(dex.type(type), elements) else null
            }
            val count = cursor.index()
            require(count <= dex.file.size - cursor.position)
            dex.charge(count)
            val values = if (keep) mutableListOf<DexValue>() else null
            repeat(count) {
                val element = value(depth + 1, keep)
                if (values != null) values.add(checkNotNull(element))
            }
            return if (values == null) null else DexValue.ArrayValue(values)
        }
        val maxWidth = when (kind) {
            0 -> 1
            2, 3 -> 2
            4, 0x10, in 0x15..0x1b -> 4
            6, 0x11 -> 8
            else -> throw IllegalArgumentException("Invalid DEX encoded value type $kind")
        }
        require(arg < maxWidth)
        var bits = 0L
        for (i in 0..arg) bits = bits or (cursor.byte().toLong() shl (i * 8))
        if (!keep) return null
        val shift = 8 * (7 - arg)
        val signed = (bits shl shift) shr shift
        return when (kind) {
            0 -> DexValue.ByteValue(signed.toByte())
            2 -> DexValue.ShortValue(signed.toShort())
            3 -> DexValue.CharValue(bits.toInt().toChar())
            4 -> DexValue.IntValue(signed.toInt())
            6 -> DexValue.LongValue(signed)
            0x10 -> DexValue.FloatValue(Float.fromBits(bits.toInt() shl (24 - 8 * arg)))
            0x11 -> DexValue.DoubleValue(Double.fromBits(bits shl shift))
            0x17 -> DexValue.Text(dex.text(bits.checkedInt()))
            0x18 -> DexValue.Type(dex.type(bits.checkedInt()))
            else -> reference(kind, bits.checkedInt())
        }
    }

    private suspend fun reference(kind: Int, index: Int): DexValue.Reference {
        val target = when (kind) {
            0x15 -> DexReferenceKind.PROTOTYPE.also { dex.file.protos.at(index) }
            0x16 -> DexReferenceKind.METHOD_HANDLE.also { require(index < dex.mapCount(8, 8)) }
            0x19 -> DexReferenceKind.FIELD.also { dex.file.fields.at(index) }
            0x1a -> DexReferenceKind.METHOD.also { dex.file.methods.at(index) }
            0x1b -> DexReferenceKind.ENUM.also { dex.file.fields.at(index) }
            else -> throw IllegalArgumentException("Invalid DEX reference type")
        }
        return DexValue.Reference(target, index)
    }
}
