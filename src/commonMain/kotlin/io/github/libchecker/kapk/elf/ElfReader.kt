package io.github.libchecker.kapk.elf

import io.github.libchecker.kapk.ElfInfo
import io.github.libchecker.kapk.ElfLayout
import io.github.libchecker.kapk.ElfLayoutEvidence
import io.github.libchecker.kapk.IssueKind
import io.github.libchecker.kapk.LoadSegment
import io.github.libchecker.kapk.ParseIssue
import io.github.libchecker.kapk.asIssue
import io.github.libchecker.kapk.binary.BinaryInput
import io.github.libchecker.kapk.binary.checkedInt
import io.github.libchecker.kapk.io.BudgetExceeded
import io.github.libchecker.kapk.io.Limit
import io.github.libchecker.kapk.io.checkRange
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Uses program headers only, including on stripped shared objects. */
internal class ElfReader(private val header: ElfHeader) {
    constructor(input: BinaryInput, size: Long) : this(ElfHeader(input, size))

    private val input get() = header.input
    private val size get() = header.size
    private val wide get() = header.wide

    private val loads = mutableListOf<LoadSegment>()
    private var dynamic: Range? = null
    private var buildId: String? = null
    private var soname: String? = null
    private val needed = mutableListOf<String>()
    private var notesLeft = 4096
    private var stringBytesLeft = 1024 * 1024

    private data class Range(val start: Long, val length: Long)

    suspend fun read(): ElfInfo {
        readHeaders(layoutOnly = false)
        dynamic?.let { dependencies(it) }
        return ElfInfo(if (wide) 64 else 32, header.little, header.type, header.machine, loads, soname, needed, buildId)
    }

    suspend fun readNeeded(issues: MutableList<ParseIssue>? = null): List<ByteArray> {
        readHeaders(layoutOnly = false, includeNotes = false)
        val raw = mutableListOf<ByteArray>()
        dynamic?.let { dependencies(it, raw, issues) }
        return raw
    }

    suspend fun layout(storedDataOffset: Long?, recovery: MutableList<ParseIssue>? = null): ElfLayout {
        readHeaders(layoutOnly = true, recovery = recovery)
        return ElfLayout(if (wide) 64 else 32, header.little, header.type, header.machine, loads, storedDataOffset)
    }

    private var declaredMin: Long? = null

    suspend fun evidence(offset: Long?, issues: MutableList<ParseIssue>): ElfLayoutEvidence {
        header.load(issues)
        if (issues.isEmpty()) readHeaders(layoutOnly = true, recovery = issues, declarations = true)
        return ElfLayoutEvidence(header.type, declaredMin, offset)
    }

    private suspend fun readHeaders(
        layoutOnly: Boolean, includeNotes: Boolean = true, recovery: MutableList<ParseIssue>? = null,
        declarations: Boolean = false,
    ) = with(header) {
        load()
        var count = header.count
        val headerSize = if (wide) 64 else 52
        if (count == 0xffff) {
            require(shoff >= headerSize && shsize >= if (wide) 64 else 40)
            checkRange(size, shoff, shsize.toLong())
            count = input.read(shoff + if (wide) 44 else 28, 4).u32().checkedInt()
        }
        if (count > 65536) throw BudgetExceeded(Limit.ENTRIES)
        if (count > 0) require(phoff >= headerSize && stride >= if (wide) 56 else 32)
        val truncated = recovery != null && phoff in 0..size && count.toLong() * stride > size - phoff
        if (truncated) count = ((size - phoff) / stride).toInt()
        else checkRange(size, phoff, count.toLong() * stride)
        val context = currentCoroutineContext()
        repeat(count) { i ->
            context.ensureActive()
            val fields = input.read(phoff + i.toLong() * stride, if (wide) 56 else 32)
            val kind = fields.u32()
            if (kind != 1L && (layoutOnly || kind != 2L && (!includeNotes || kind != 4L))) return@repeat
            try {
                var flags = if (wide) fields.u32().toInt() else 0
                val offset = fields.word()
                val address = fields.word()
                fields.skip(if (wide) 8 else 4)
                val fileSize = fields.word()
                val memSize = fields.word()
                if (!wide) flags = fields.u32().toInt()
                val align = fields.word()
                if (declarations && (align == 0L || (align and (align - 1)) == 0L)) {
                    declaredMin = minOf(declaredMin ?: align, align)
                }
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
            } catch (e: IllegalArgumentException) {
                if (recovery == null) throw e
                if (recovery.size >= 1024) throw BudgetExceeded(Limit.NODES)
                recovery.add(ParseIssue(e.asIssue().kind, "Invalid PT_LOAD at program header $i"))
            }
        }
        if (!declarations && !recovery.isNullOrEmpty()) require(loads.isNotEmpty()) { "No valid PT_LOAD" }
        if (truncated) {
            val error = IllegalArgumentException("Truncated program header table")
            if (!declarations && loads.isEmpty()) throw error
            requireNotNull(recovery).add(error.asIssue())
        }
    }

    private suspend fun notes(start: Long, end: Long) = with(header) {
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

    private suspend fun dependencies(
        segment: Range, raw: MutableList<ByteArray>? = null, issues: MutableList<ParseIssue>? = null,
    ) = with(header) {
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
                14L -> if (raw == null) name = record.word()
            }
        }
        require(terminated) { "Missing DT_NULL" }
        if (name == null && offsets.isEmpty()) return@with
        val va = requireNotNull(address)
        val span = length ?: 1L
        fun maps(load: LoadSegment) = va >= load.virtualAddress && va - load.virtualAddress <= load.fileSize - span
        val load = if (length == null && issues != null) {
            requireNotNull(loads.singleOrNull(::maps)) { "Missing DT_STRSZ without a unique file-backed PT_LOAD" }
        } else {
            requireNotNull(length) { "Missing DT_STRSZ" }
            requireNotNull(loads.firstOrNull(::maps)) { "String table outside file-backed PT_LOAD" }
        }
        val bytes = length ?: (load.fileSize - (va - load.virtualAddress)).also {
            requireNotNull(issues).add(ParseIssue(IssueKind.MALFORMED, "Missing DT_STRSZ, bounded by PT_LOAD"))
        }
        val start = load.offset + (va - load.virtualAddress)
        name?.let { soname = string(start, bytes, it).decodeToString(throwOnInvalidSequence = true) }
        for (offset in offsets) {
            val encoded = string(start, bytes, offset)
            if (raw == null) needed += encoded.decodeToString(throwOnInvalidSequence = true)
            else raw.add(encoded)
        }
    }

    private suspend fun string(start: Long, bytes: Long, relative: Long): ByteArray {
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
                    return encoded
                }
            }
            position += width
        }
        if (limit < bytes - relative) throw BudgetExceeded(Limit.STRINGS)
        throw IllegalArgumentException("Unterminated ELF string")
    }
}
