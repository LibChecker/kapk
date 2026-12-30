package io.github.libchecker.kapk

import io.github.libchecker.kapk.binary.MemoryInput
import io.github.libchecker.kapk.elf.ElfHeader
import io.github.libchecker.kapk.elf.ElfPrefixInput
import io.github.libchecker.kapk.elf.ElfReader
import io.github.libchecker.kapk.io.BudgetExceeded
import io.github.libchecker.kapk.io.Limit
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

private const val COPY_BLOCK = 4096
private const val MEMORY_LIMIT = 1024 * 1024

/** The caller owns the already decoded stream. Never infer a length from available(). */
suspend fun Elf.layoutEvidence(
    input: InputStream, size: Long, options: ApkOptions = Apk.defaultOptions, checkCancelled: () -> Unit = {},
): ParseResult<ElfLayoutEvidence> = parse { issues ->
    val source = ElfStream(input, options, checkCancelled)
    source.check()
    if (size < 0) throw UnsupportedOperationException("Unknown ELF stream size")
    val prefix = ElfPrefixInput(source::read, size, options.maxBufferBytes)
    val header = ElfHeader(prefix, size).also { it.checkCancelled = checkCancelled }
    ElfReader(header).evidence(null, issues)
}

/**
 * Borrow one complete, decoded stream. Pass a private directory to allow spill beyond
 * min(1 MiB, maxBufferBytes). The temporary file belongs to this call only.
 */
suspend fun <T> Elf.withDetails(
    input: InputStream,
    size: Long? = null,
    options: ApkOptions = Apk.defaultOptions,
    temporaryDirectory: File? = null,
    checkCancelled: () -> Unit = {},
    block: suspend (ElfDetails) -> ParseResult<T>,
): ParseResult<T> = parse {
    val source = ElfStream(input, options, checkCancelled)
    source.check()
    require(size == null || size >= 0) { "Negative ELF stream size" }
    if (size != null) source.requireBudget(size)
    val limit = minOf(MEMORY_LIMIT, options.maxBufferBytes)
    if (size != null && size > limit && temporaryDirectory == null) throw BudgetExceeded(Limit.WINDOW)
    val capacity = when {
        size == null -> minOf(limit.toLong(), options.inputBytes, options.outputBytes).toInt()
        size <= limit -> size.toInt()
        else -> 0
    }
    val bytes = ByteArray(capacity)
    var filled = 0
    while (filled < capacity) {
        val n = source.read(bytes, filled, capacity - filled)
        if (n < 0) break
        filled += n
    }
    // Probe once to distinguish an exact fit from a longer stream. Never hand the
    // probe byte to a parser or sink until both length and budget have been checked.
    val first = if (filled < capacity) -1 else source.next(size)
    if (first == -1) {
        require(size == null || size == filled.toLong()) { "Truncated ELF stream" }
        val view = ElfDetails(ElfHeader(MemoryInput(bytes, filled), filled.toLong()), null)
        userCallback { view.query { it.checked(checkCancelled, block) } }
    } else {
        if (temporaryDirectory == null) throw BudgetExceeded(Limit.WINDOW)
        TemporaryElf(temporaryDirectory).use { temp ->
            temp.file.outputStream().use { output ->
                var at = 0
                while (at < filled) {
                    source.check()
                    val n = minOf(COPY_BLOCK, filled - at)
                    output.write(bytes, at, n)
                    at += n
                }
                output.write(first)
                val buffer = ByteArray(COPY_BLOCK)
                val end = minOf(size ?: Long.MAX_VALUE, options.inputBytes, options.outputBytes)
                while (source.consumed < end) {
                    val count = minOf(buffer.size.toLong(), end - source.consumed).toInt()
                    val n = source.read(buffer, 0, count)
                    if (n < 0) break
                    output.write(buffer, 0, n)
                }
                if (source.consumed == end) source.next(size)
            }
            source.check()
            require(size == null || source.consumed == size) { "Truncated ELF stream" }
            userCallback { withDetails(temp.file, options, checkCancelled, block) }
        }
    }
}.flatMap { it }

suspend fun <T> Elf.withDetails(
    file: File, options: ApkOptions = Apk.defaultOptions, checkCancelled: () -> Unit,
    block: suspend (ElfDetails) -> ParseResult<T>,
): ParseResult<T> {
    currentCoroutineContext().ensureActive()
    checkCancelled()
    return withDetails(file, options) { it.checked(checkCancelled, block) }
}

suspend fun <T> Elf.withDetails(
    bytes: ByteArray, checkCancelled: () -> Unit, block: suspend (ElfDetails) -> ParseResult<T>,
): ParseResult<T> = withDetails(bytes) { it.checked(checkCancelled, block) }

private suspend fun <T> ElfDetails.checked(
    checkCancelled: () -> Unit, block: suspend (ElfDetails) -> ParseResult<T>,
): ParseResult<T> {
    currentCoroutineContext().ensureActive()
    checkCancelled()
    onCheck(checkCancelled)
    return block(this)
}

private class TemporaryElf(directory: File) : Closeable {
    val file = File.createTempFile("kapk-elf-", ".tmp", directory)
    override fun close() {
        if (!file.delete() && file.exists()) throw IOException("Failed to remove temporary ELF file")
    }
}

private class ElfStream(
    private val input: InputStream, private val options: ApkOptions, private val checkCancelled: () -> Unit,
) {
    var consumed = 0L
        private set

    suspend fun check() {
        currentCoroutineContext().ensureActive()
        userCallback(checkCancelled)
    }

    fun requireBudget(size: Long) {
        if (size > options.inputBytes) throw BudgetExceeded(Limit.INPUT)
        if (size > options.outputBytes) throw BudgetExceeded(Limit.OUTPUT)
    }

    suspend fun next(size: Long?): Int {
        check()
        val byte = input.read()
        check()
        if (byte != -1) {
            require(byte in 0..255) { "Invalid stream byte" }
            require(size == null || consumed < size) { "ELF stream exceeds declared size" }
            if (consumed == Long.MAX_VALUE) throw BudgetExceeded(Limit.INPUT)
            requireBudget(consumed + 1)
            consumed++
        }
        return byte
    }

    suspend fun read(bytes: ByteArray, offset: Int, count: Int): Int {
        check()
        val request = minOf(count, COPY_BLOCK)
        requireBudget(consumed + request)
        val n = input.read(bytes, offset, request)
        check()
        if (n == -1) return -1
        if (n == 0) {
            // Some stream wrappers return zero instead of making progress on bulk reads.
            val byte = next(null)
            if (byte < 0) return -1
            bytes[offset] = byte.toByte()
            return 1
        }
        if (n !in 1..request) throw IOException("Invalid ELF stream read count")
        consumed += n
        return n
    }
}
