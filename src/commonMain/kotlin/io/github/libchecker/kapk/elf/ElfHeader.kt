package io.github.libchecker.kapk.elf

import io.github.libchecker.kapk.IssueKind
import io.github.libchecker.kapk.ParseIssue
import io.github.libchecker.kapk.binary.BinaryInput
import io.github.libchecker.kapk.io.BinaryReader
import io.github.libchecker.kapk.userCallback
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal class ElfHeader(val input: BinaryInput, val size: Long) {
    var checkCancelled: (() -> Unit)? = null

    fun checkActive(context: CoroutineContext) {
        context.ensureActive()
        checkCancelled?.let { userCallback(it) }
    }

    var little = true
        private set
    var wide = true
        private set
    var type = 0
        private set
    var machine = 0
        private set
    var phoff = 0L
        private set
    var shoff = 0L
        private set
    var stride = 0
        private set
    var count = 0
        private set
    var shsize = 0
        private set
    var sections = 0
        private set
    private var loaded = false

    fun BinaryReader.u16(): Int =
        if (little) readU16Le() else (readU8() shl 8) or readU8()

    fun BinaryReader.u32(): Long =
        if (little) readU32Le() else (u16().toLong() shl 16) or u16().toLong()

    fun BinaryReader.word(): Long {
        if (!wide) return u32()
        if (little) return readOffsetLe()
        val high = u32()
        require(high <= Int.MAX_VALUE) { "ELF value outside signed range" }
        return (high shl 32) or u32()
    }

    suspend fun load(evidence: MutableList<ParseIssue>? = null) {
        checkActive(currentCoroutineContext())
        if (loaded) return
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
        val version = header.u32()
        if (evidence != null) {
            header.seek(headerSize - 16 - 12)
            val declared = header.u16()
            if (version != 1L) evidence.add(ParseIssue(IssueKind.MALFORMED, "Invalid ELF version $version"))
            if (declared != headerSize) evidence.add(ParseIssue(IssueKind.MALFORMED, "Invalid ELF header size $declared"))
            // Never follow offsets from a damaged header or cache it for later strict queries.
            if (evidence.isNotEmpty()) return
            header.seek(8)
        }
        require(version == 1L)
        header.skip(if (wide) 8 else 4)
        phoff = header.word()
        shoff = header.word()
        header.skip(4)
        require(header.u16() == headerSize)
        stride = header.u16()
        count = header.u16()
        shsize = header.u16()
        sections = header.u16()
        loaded = true
    }
}
