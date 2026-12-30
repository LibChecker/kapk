package io.github.libchecker.kapk

import io.github.libchecker.kapk.binary.binaryInput
import io.github.libchecker.kapk.elf.ElfReader
import io.github.libchecker.kapk.elf.ElfPrefixInput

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

/** Program headers only. ZIP alignment and ELF load alignment are independent. */
data class ElfLayout(
    val bits: Int,
    val littleEndian: Boolean,
    val type: Int,
    val machine: Int,
    val loads: List<LoadSegment>,
    val storedDataOffset: Long?,
) {
    val minLoadAlignment: Long? get() = loads.minOfOrNull { it.alignment }
    val loadAligned16KiB: Boolean? get() = if (loads.isEmpty()) null else loads.all { it.aligned16KiB }
    val zipAlignment: Long? get() = storedDataOffset?.takeLowestOneBit()
    val zipAligned16KiB: Boolean? get() = storedDataOffset?.let { it % 16384 == 0L }
}

object Elf {
    suspend fun read(bytes: ByteArray): ParseResult<ElfInfo> =
        parse { ElfReader(bytes.binaryInput(), bytes.size.toLong()).read() }
}

@Throws(Exception::class)
suspend fun ApkArchive.elf(path: String): ParseResult<ElfInfo> = parse {
    readElf(requireEntry(path))
}

/** Inspect the selected record without another lookup by name. */
@Throws(Exception::class)
suspend fun ApkArchive.elf(entry: ApkEntry): ParseResult<ElfInfo> = parse { readElf(entry) }

private suspend fun ApkArchive.readElf(entry: ApkEntry): ElfInfo {
    checkOpen()
    zip.requireOwned(entry)
    return ElfReader(binaryInput(entry), entry.size).read()
}

/** Inspect the ELF header and PT_LOAD records without decoding notes or dependencies. */
@Throws(Exception::class)
suspend fun ApkArchive.elfLayout(path: String): ParseResult<ElfLayout> = parse {
    readLayout(requireEntry(path))
}

/** A successful layout read does not certify the tail of the entry or its CRC. */
@Throws(Exception::class)
suspend fun ApkArchive.elfLayout(entry: ApkEntry): ParseResult<ElfLayout> = parse { readLayout(entry) }

suspend fun ApkArchive.recoverElfLayout(entry: ApkEntry): ParseResult<ElfLayout> = parse { readLayout(entry, it) }

private suspend fun ApkArchive.readLayout(entry: ApkEntry, recovery: MutableList<ParseIssue>? = null): ElfLayout {
    checkOpen()
    zip.requireOwned(entry)
    if (entry.isStored) {
        val offset = zip.storedDataOffset(entry)
        val input = session.root.slice(offset, entry.size).binaryInput()
        return ElfReader(input, entry.size).layout(offset, recovery)
    }
    if (!entry.isDeflated) throw UnsupportedOperationException("ZIP compression method ${entry.method}")
    return withEntryReader(entry) { reader ->
        val input = ElfPrefixInput(reader, entry.size, options.maxBufferBytes)
        ElfReader(input, entry.size).layout(null, recovery)
    }
}
