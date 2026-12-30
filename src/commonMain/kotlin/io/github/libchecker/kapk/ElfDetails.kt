package io.github.libchecker.kapk

import io.github.libchecker.kapk.binary.DexPageInput
import io.github.libchecker.kapk.binary.binaryInput
import io.github.libchecker.kapk.elf.ElfHeader
import io.github.libchecker.kapk.elf.ElfReader
import io.github.libchecker.kapk.elf.ElfSymbolReader

enum class ElfTableKind { SYMTAB, DYNSYM }
enum class ElfTableAction { VISIT, SKIP, STOP }
data class ElfSymbolTable(val index: Int, val kind: ElfTableKind)
data class ElfSymbol(val table: ElfSymbolTable, val name: String, val binding: Int, val type: Int, val defined: Boolean)
data class ElfSymbolSummary(val hasSections: Boolean, val hasStaticTable: Boolean?, val reachedEnd: Boolean)
data class ElfSymbolLimits(val maxSymbols: Int = 1_000_000, val maxNameBytes: Int = 64 * 1024 * 1024) {
    init { require(maxSymbols >= 0 && maxNameBytes >= 0) }
}

fun interface ElfSymbolVisitor {
    fun table(table: ElfSymbolTable): ElfTableAction = ElfTableAction.VISIT
    /** Optional name selection, sampled once. Empty selects all. Other names still count toward limits. */
    fun namePrefixes(): List<String> = emptyList()

    /** Return false to stop the entire traversal. */
    fun symbol(symbol: ElfSymbol): Boolean
}

/** Sequential queries only. The input is borrowed until the enclosing block returns. */
class ElfDetails internal constructor(private var header: ElfHeader?, private val storedOffset: Long?) {
    private fun active() = checkNotNull(header) { "ELF view closed" }
    internal fun close() { header = null }
    internal fun onCheck(checkCancelled: () -> Unit) {
        active().checkCancelled = checkCancelled
    }

    suspend fun layout(): ParseResult<ElfLayout> = parse { ElfReader(active()).layout(storedOffset) }
    suspend fun recoverLayout(): ParseResult<ElfLayout> = parse { ElfReader(active()).layout(storedOffset, it) }
    suspend fun layoutEvidence(): ParseResult<ElfLayoutEvidence> = parse { ElfReader(active()).evidence(storedOffset, it) }
    suspend fun recoverNeeded(): ParseResult<List<ByteArray>> = parse { ElfReader(active()).readNeeded(it) }

    /** Out-of-range ordinary section indices count as nonzero, without following them. */
    @Throws(Exception::class)
    suspend fun recoverSymbols(
        limits: ElfSymbolLimits = ElfSymbolLimits(),
        visitor: ElfSymbolVisitor,
    ): ParseResult<ElfSymbolSummary> = parse { ElfSymbolReader(active(), limits).visit(visitor, it) }

    suspend fun needed(): ParseResult<List<ByteArray>> = parse { ElfReader(active()).readNeeded() }

    @Throws(Exception::class)
    suspend fun visitSymbols(
        limits: ElfSymbolLimits = ElfSymbolLimits(),
        visitor: ElfSymbolVisitor,
    ): ParseResult<ElfSymbolSummary> = parse { ElfSymbolReader(active(), limits).visit(visitor) }
}

internal suspend fun <T> ElfDetails.query(block: suspend (ElfDetails) -> ParseResult<T>): ParseResult<T> =
    try { block(this) } finally { close() }

suspend fun <T> Elf.withDetails(bytes: ByteArray, block: suspend (ElfDetails) -> ParseResult<T>): ParseResult<T> =
    ElfDetails(ElfHeader(bytes.binaryInput(), bytes.size.toLong()), null).query(block)

suspend fun <T> ApkArchive.withElfDetails(
    entry: ApkEntry, block: suspend (ElfDetails) -> ParseResult<T>,
): ParseResult<T> = parse {
    checkOpen()
    zip.requireOwned(entry)
    val offset = if (entry.isStored) zip.storedDataOffset(entry) else null
    val input = if (offset == null) binaryInput(entry) else DexPageInput(session.root.slice(offset, entry.size))
    ElfDetails(ElfHeader(input, entry.size), offset)
}.flatMap { it.query(block) }

suspend fun Elf.layout(bytes: ByteArray) = withDetails(bytes) { it.layout() }
suspend fun Elf.recoverLayout(bytes: ByteArray) = withDetails(bytes) { it.recoverLayout() }
suspend fun Elf.needed(bytes: ByteArray) = withDetails(bytes) { it.needed() }
suspend fun ApkArchive.elfNeeded(entry: ApkEntry) = withElfDetails(entry) { it.needed() }

@Throws(Exception::class)
suspend fun Elf.visitSymbols(bytes: ByteArray, visitor: ElfSymbolVisitor) =
    visitSymbols(bytes, ElfSymbolLimits(), visitor)

@Throws(Exception::class)
suspend fun Elf.visitSymbols(bytes: ByteArray, limits: ElfSymbolLimits, visitor: ElfSymbolVisitor) =
    withDetails(bytes) { it.visitSymbols(limits, visitor) }

@Throws(Exception::class)
suspend fun ApkArchive.visitElfSymbols(entry: ApkEntry, visitor: ElfSymbolVisitor) =
    visitElfSymbols(entry, ElfSymbolLimits(), visitor)

@Throws(Exception::class)
suspend fun ApkArchive.visitElfSymbols(entry: ApkEntry, limits: ElfSymbolLimits, visitor: ElfSymbolVisitor) =
    withElfDetails(entry) { it.visitSymbols(limits, visitor) }
