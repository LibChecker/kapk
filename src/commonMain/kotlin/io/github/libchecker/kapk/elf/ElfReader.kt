package io.github.libchecker.kapk.elf

import io.github.libchecker.kapk.ElfInfo
import io.github.libchecker.kapk.ElfLayout
import io.github.libchecker.kapk.LoadSegment
import io.github.libchecker.kapk.binary.BinaryInput
import io.github.libchecker.kapk.binary.checkedInt
import io.github.libchecker.kapk.io.BinaryReader
import io.github.libchecker.kapk.io.BudgetExceeded
import io.github.libchecker.kapk.io.Limit
import io.github.libchecker.kapk.io.checkRange
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Uses program headers only, including on stripped shared objects. */
internal class ElfReader(private val input: BinaryInput, private val size: Long) {
    private var little = true
    private var wide = true
    private var type = 0
    private var machine = 0
    private val loads = mutableListOf<LoadSegment>()
    private var dynamic: Range? = null
    private var buildId: String? = null
    private var soname: String? = null
    private val needed = mutableListOf<String>()
    private var notesLeft = 4096
    private var stringBytesLeft = 1024 * 1024

    private data class Range(val start: Long, val length: Long)

    private fun BinaryReader.u16(): Int =
        if (little) readU16Le() else (readU8() shl 8) or readU8()

    private fun BinaryReader.u32(): Long =
        if (little) readU32Le() else (u16().toLong() shl 16) or u16().toLong()

    private fun BinaryReader.word(): Long {
        if (!wide) return u32()
        if (little) return readOffsetLe()
        val high = u32()
        require(high <= Int.MAX_VALUE) { "ELF value outside signed range" }
        return (high shl 32) or u32()
    }

    suspend fun read(): ElfInfo {
        readHeaders(layoutOnly = false)
        dynamic?.let { dependencies(it) }
        return ElfInfo(if (wide) 64 else 32, little, type, machine, loads, soname, needed, buildId)
    }

    suspend fun layout(storedDataOffset: Long?): ElfLayout {
        readHeaders(layoutOnly = true)
        return ElfLayout(if (wide) 64 else 32, little, type, machine, loads, storedDataOffset)
    }

    private suspend fun readHeaders(layoutOnly: Boolean) {
        val ident = input.read(0, 16)
        require(ident.readU32Le() == 0x464c457fL) { "Invalid ELF magic" }
        val elfClass = ident.readU8()
        val encoding = ident.readU8()
        require(elfClass in 1..2 && encoding in 1..2 && ident.readU8() == 1)
        wide = elfClass == 2
        little = encoding == 1
        val headerSize = if (wide) 64 else 52
        val header = input.read(16, headerSize - 16)
        type = header.u16()
        machine = header.u16()
        require(header.u32() == 1L)
        header.skip(if (wide) 8 else 4)
        val phoff = header.word()
        val shoff = header.word()
        header.skip(4)
        require(header.u16() == headerSize)
        val stride = header.u16()
        var count = header.u16()
        if (count == 0xffff) {
            val shsize = header.u16()
            require(shoff >= headerSize && shsize >= if (wide) 64 else 40)
            checkRange(size, shoff, shsize.toLong())
            count = input.read(shoff + if (wide) 44 else 28, 4).u32().checkedInt()
        }
        if (count > 65536) throw BudgetExceeded(Limit.ENTRIES)
        if (count > 0) require(phoff >= headerSize && stride >= if (wide) 56 else 32)
        checkRange(size, phoff, count.toLong() * stride)
        val context = currentCoroutineContext()
        repeat(count) { i ->
            context.ensureActive()
            val fields = input.read(phoff + i.toLong() * stride, if (wide) 56 else 32)
            val kind = fields.u32()
            if (kind != 1L && (layoutOnly || kind != 2L && kind != 4L)) return@repeat
            var flags = if (wide) fields.u32().toInt() else 0
            val offset = fields.word()
            val address = fields.word()
            fields.skip(if (wide) 8 else 4)
            val fileSize = fields.word()
            val memSize = fields.word()
            if (!wide) flags = fields.u32().toInt()
            val align = fields.word()
            checkRange(size, offset, fileSize)
            when (kind) {
                1L -> {
                    require(fileSize <= memSize && address <= Long.MAX_VALUE - memSize)
                    require(align == 0L || (align and (align - 1)) == 0L)
                    loads += LoadSegment(offset, address, fileSize, memSize, flags, align)
                }
                2L -> {
                    require(dynamic == null) { "Multiple dynamic segments" }
                    dynamic = Range(offset, fileSize)
                }
                4L -> notes(offset, offset + fileSize)
            }
        }
    }

    private suspend fun notes(start: Long, end: Long) {
        var at = start
        while (at < end) {
            currentCoroutineContext().ensureActive()
            if (--notesLeft < 0) throw BudgetExceeded(Limit.NODES)
            require(end - at >= 12)
            val note = input.read(at, 12)
            val nameSize = note.u32()
            val dataSize = note.u32()
            val kind = note.u32()
            at += 12
            val paddedName = (nameSize + 3) and -4L
            val paddedData = (dataSize + 3) and -4L
            require(paddedName + paddedData <= end - at)
            if (kind == 3L && nameSize == 4L && input.read(at, 4).readU32Le() == 0x00554e47L) {
                require(dataSize in 1..4096)
                buildId = input.read(at + paddedName, dataSize.toInt()).readBytes(dataSize.toInt()).toHexString()
            }
            at += paddedName + paddedData
        }
    }

    private suspend fun dependencies(segment: Range) {
        val stride = if (wide) 16 else 8
        val count = segment.length / stride
        if (count > 65536) throw BudgetExceeded(Limit.ENTRIES)
        var address: Long? = null
        var length: Long? = null
        var name: Long? = null
        var terminated = false
        val offsets = mutableListOf<Long>()
        for (i in 0 until count) {
            currentCoroutineContext().ensureActive()
            val record = input.read(segment.start + i * stride, stride)
            when (record.word()) {
                0L -> {
                    terminated = true
                    break
                }
                1L -> offsets.add(record.word())
                5L -> address = record.word()
                10L -> length = record.word()
                14L -> name = record.word()
            }
        }
        require(terminated) { "Missing DT_NULL" }
        if (name == null && offsets.isEmpty()) return
        val va = requireNotNull(address)
        val bytes = requireNotNull(length)
        val load = requireNotNull(loads.firstOrNull {
            va >= it.virtualAddress && va - it.virtualAddress <= it.fileSize - bytes
        }) { "String table outside file-backed PT_LOAD" }
        val start = load.offset + (va - load.virtualAddress)
        name?.let { soname = string(start, bytes, it) }
        for (offset in offsets) needed += string(start, bytes, offset)
    }

    private suspend fun string(start: Long, bytes: Long, relative: Long): String {
        require(relative in 0 until bytes)
        val limit = minOf(bytes - relative, 65536L, stringBytesLeft.toLong()).toInt()
        var position = 0
        while (position < limit) {
            currentCoroutineContext().ensureActive()
            val width = minOf(256, limit - position)
            val block = input.read(start + relative + position, width)
            while (block.remaining > 0) {
                if (block.readU8() == 0) {
                    val length = position + block.position - 1
                    stringBytesLeft -= length + 1
                    val encoded = if (position == 0) {
                        block.seek(0)
                        block.readBytes(length)
                    } else {
                        input.read(start + relative, length).readBytes(length)
                    }
                    return encoded.decodeToString(throwOnInvalidSequence = true)
                }
            }
            position += width
        }
        if (limit < bytes - relative) throw BudgetExceeded(Limit.STRINGS)
        throw IllegalArgumentException("Unterminated ELF string")
    }
}
