package io.github.libchecker.kapk

import io.github.libchecker.kapk.binary.DexPageInput
import io.github.libchecker.kapk.elf.ElfHeader
import io.github.libchecker.kapk.io.FileArchiveSource
import io.github.libchecker.kapk.io.ReadBudget
import io.github.libchecker.kapk.io.ReadSession
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okio.Path.Companion.toPath
import okio.Sink
import okio.buffer
import okio.use

/** Open a standalone ELF file on the caller's thread. */
suspend fun <T> Elf.withDetails(
    path: String, options: ApkOptions = Apk.defaultOptions, block: suspend (ElfDetails) -> ParseResult<T>,
): ParseResult<T> = parse {
    val source = FileArchiveSource(systemFiles, path.toPath())
    try {
        // Symbol names can jump between thousands of distant offsets. Grow the LRU on demand.
        val pages = (options.maxBufferBytes / 4096).coerceIn(1, 1024)
        ReadSession(source, ReadBudget(options.inputBytes, 0), pageSize = 4096, maxPages = pages).use { session ->
            val header = ElfHeader(DexPageInput(session.root), source.size)
            userCallback { ElfDetails(header, null).query(block) }
        }
    } finally {
        source.close()
    }
}.flatMap { it }

suspend fun Elf.layout(path: String, options: ApkOptions = Apk.defaultOptions) = withDetails(path, options) { it.layout() }
suspend fun Elf.recoverLayout(path: String, options: ApkOptions = Apk.defaultOptions) =
    withDetails(path, options) { it.recoverLayout() }
suspend fun Elf.needed(path: String, options: ApkOptions = Apk.defaultOptions) = withDetails(path, options) { it.needed() }

@Throws(Exception::class)
suspend fun Elf.visitSymbols(
    path: String, options: ApkOptions = Apk.defaultOptions, limits: ElfSymbolLimits = ElfSymbolLimits(),
    visitor: ElfSymbolVisitor,
) = withDetails(path, options) { it.visitSymbols(limits, visitor) }

/** Write a new private file once. The caller owns cleanup, including on failure or cancellation. */
suspend fun ApkArchive.stageElf(entry: ApkEntry, path: String): ParseResult<Unit> =
    stageElfTo(entry) { systemFiles.sink(path.toPath(), mustCreate = true) }

internal suspend fun ApkArchive.stageElfTo(entry: ApkEntry, open: () -> Sink): ParseResult<Unit> = parse {
    checkOpen()
    zip.requireOwned(entry)
    open().buffer().use { sink ->
        // The sink copies synchronously, so a private output block can be reused.
        // Public readEntryTo callbacks still receive independent arrays.
        val blocks = if (entry.isDeflated) session.root.blockInflater() else null
        if (blocks == null) {
            zip.readTo(entry) { sink.write(it) }
        } else {
            val buffer = ByteArray(64 * 1024)
            zip.readBlocks(entry, blocks, buffer) { input ->
                while (true) {
                    val n = input.read(buffer)
                    if (n == 0) break
                    sink.write(buffer, 0, n)
                }
                true
            }
        }
    }
    currentCoroutineContext().ensureActive()
}
