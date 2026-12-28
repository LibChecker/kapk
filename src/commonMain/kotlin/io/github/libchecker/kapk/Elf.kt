package io.github.libchecker.kapk

import io.github.libchecker.kapk.binary.binaryInput
import io.github.libchecker.kapk.elf.ElfReader

data class LoadSegment(
    val offset: Long,
    val virtualAddress: Long,
    val fileSize: Long,
    val memorySize: Long,
    val flags: Int,
    val alignment: Long,
) {
    val aligned16KiB: Boolean get() =
        alignment >= 16384 && offset % 16384 == virtualAddress % 16384
}

data class ElfInfo(
    val bits: Int,
    val littleEndian: Boolean,
    val type: Int,
    val machine: Int,
    val loads: List<LoadSegment>,
    val soname: String?,
    val needed: List<String>,
    val buildId: String?,
) {
    /** Only the ELF load segments. ZIP alignment is reported by NativeLibrary. */
    val loadAligned16KiB: Boolean? get() = if (loads.isEmpty()) null else loads.all { it.aligned16KiB }
}

object Elf {
    suspend fun read(bytes: ByteArray): ParseResult<ElfInfo> =
        parse { ElfReader(bytes.binaryInput(), bytes.size.toLong()).read() }
}

@Throws(Exception::class)
suspend fun ApkArchive.elf(path: String): ParseResult<ElfInfo> = parse {
    val entry = requireEntry(path)
    ElfReader(binaryInput(entry), entry.size).read()
}
