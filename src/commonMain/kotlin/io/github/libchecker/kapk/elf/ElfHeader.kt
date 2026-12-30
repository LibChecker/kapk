package io.github.libchecker.kapk.elf

import io.github.libchecker.kapk.binary.BinaryInput
import io.github.libchecker.kapk.io.BinaryReader
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal class ElfHeader(val input: BinaryInput, val size: Long) {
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

    suspend fun load() {
        currentCoroutineContext().ensureActive()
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
        require(header.u32() == 1L)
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
