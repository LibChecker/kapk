package io.github.libchecker.kapk

import io.github.libchecker.kapk.binary.BinaryInput
import io.github.libchecker.kapk.binary.MemoryInput
import io.github.libchecker.kapk.binary.binaryInput
import io.github.libchecker.kapk.binary.dexInput
import io.github.libchecker.kapk.dex.DexAccess
import io.github.libchecker.kapk.dex.DexReader
import io.github.libchecker.kapk.io.BinaryReader
import io.github.libchecker.kapk.io.BudgetExceeded
import io.github.libchecker.kapk.io.Limit
import io.github.libchecker.kapk.io.ReadBudget
import io.github.libchecker.kapk.io.checkRange
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Work limits shared by all operations on one logical DEX. Lengths count UTF-16 code units. */
data class DexLimits(
    val maxRecords: Int = 1_000_000,
    val maxStringChars: Int = 8 * 1024 * 1024,
    val maxStringLength: Int = 1024 * 1024,
    val maxValueDepth: Int = 32,
    val maxCodeUnits: Long = 32L * 1024 * 1024,
) {
    init {
        require(maxCodeUnits >= 0)
        require(maxRecords >= 0 && maxStringChars >= 0 && maxStringLength >= 0 && maxValueDepth in 0..64)
    }
}

/** A single-reader view of one logical DEX string pool. Close the view before its source. */
class DexStringView internal constructor(
    access: DexAccess,
    private val owner: ApkArchive?,
) : AutoCloseable {
    val header = access.header
    /** Size of the physical DEX, shared by its logical headers. */
    val containerSize: Long = access.file.physicalSize
    /** Bytes outside the declared data section, excluded from every table and data read. */
    val trailingBytes: Long = containerSize - access.file.size
    private var active: DexAccess? = access

    internal suspend fun access(): DexAccess {
        currentCoroutineContext().ensureActive()
        owner?.checkOpen()
        return checkNotNull(active) { "DEX view closed" }
    }

    /** Null means the declared length exceeds the caller's length cap. */
    @Throws(Exception::class)
    suspend fun stringAt(index: Int, maxChars: Int = Int.MAX_VALUE): ParseResult<String?> =
        parse { access().string(index, maxChars, false) }

    @Throws(Exception::class)
    suspend fun findString(value: String): ParseResult<Int?> = parse { access().findString(value) }

    /** Includes strings without any code references. Skip oversized hits and continue the range. */
    @Throws(Exception::class)
    suspend fun stringsWithPrefix(prefix: String, maxChars: Int = 16384): ParseResult<List<String>> = parse {
        require(maxChars >= 0)
        val reader = access()
        var index = reader.lowerBound(prefix)
        buildList {
            while (index < header.strings && reader.string(index, prefix.length, true) == prefix) {
                reader.charge()
                reader.string(index++, maxChars, false)?.let { add(it) }
            }
        }
    }

    override fun close() {
        active = null
    }
}

/** A single-reader scope. Close it before its archive and use separate views for concurrent queries. */
class DexView internal constructor(
    access: DexAccess,
    owner: ApkArchive?,
    internal val intArrays: ClassIntArrays,
) : AutoCloseable {
    /** Shares this view's cache, budgets and lifetime. Closing either view closes both. */
    val strings = DexStringView(access, owner)
    val header get() = strings.header
    val containerSize get() = strings.containerSize
    val trailingBytes get() = strings.trailingBytes

    internal suspend fun access(): DexAccess = strings.access()

    /** Null means the declared length exceeds the caller's length cap. */
    @Throws(Exception::class)
    suspend fun stringAt(index: Int, maxChars: Int = Int.MAX_VALUE): ParseResult<String?> =
        strings.stringAt(index, maxChars)

    @Throws(Exception::class)
    suspend fun findString(value: String): ParseResult<Int?> = strings.findString(value)

    /** Includes strings without any code references. Skip oversized hits and continue the range. */
    @Throws(Exception::class)
    suspend fun stringsWithPrefix(prefix: String, maxChars: Int = 16384): ParseResult<List<String>> =
        strings.stringsWithPrefix(prefix, maxChars)

    @Throws(Exception::class)
    suspend fun methodAt(index: Int): ParseResult<DexMethod> = parse { access().method(index) }

    @Throws(Exception::class)
    suspend fun fieldAt(index: Int): ParseResult<DexField> = parse { access().field(index) }

    override fun close() = strings.close()
}

/**
 * Borrow a raw DEX source to query its string pool without loading the entire file.
 * For DEX 041, [headerOffset] selects a logical header within the physical container.
 * Keep [source] unchanged and open until the view closes. Each view has its own [limits]
 * and charges [inputBytes] before every read, including failed reads and header validation.
 */
@Throws(Exception::class)
suspend fun Dex.openStrings(
    source: RandomAccessSource,
    headerOffset: Long = 0,
    limits: DexLimits = DexLimits(),
    inputBytes: Long = 512L * 1024 * 1024,
): ParseResult<DexStringView> = parse {
    val size = source.size
    val budget = ReadBudget(inputBytes, outputBytes = 0)
    val input = BinaryInput { offset, count ->
        val context = currentCoroutineContext()
        context.ensureActive()
        checkRange(size, offset, count.toLong())
        budget.reserveInput(count.toLong())
        val bytes = source.readAt(offset, count)
        context.ensureActive()
        if (bytes.size != count) throw ApkException(ParseIssue(IssueKind.IO, "Unexpected read size at $offset"))
        BinaryReader(bytes)
    }
    val file = DexReader(input, size)
    DexStringView(DexAccess(file, file.header(headerOffset), limits), null)
}

internal suspend fun BinaryInput.dexView(size: Long, offset: Long, limits: DexLimits, owner: ApkArchive?): DexView {
    val file = DexReader(this, size)
    val arrays = if (this is MemoryInput) ResidentIntArrays else PagedIntArrays
    return DexView(DexAccess(file, file.header(offset), limits), owner, arrays)
}

/** Borrows the caller's bytes. Keep the array unchanged while the view is open. */
@Throws(Exception::class)
suspend fun Dex.open(bytes: ByteArray, headerOffset: Long = 0, limits: DexLimits = DexLimits()): ParseResult<DexView> =
    parse { bytes.binaryInput().dexView(bytes.size.toLong(), headerOffset, limits, null) }

@Throws(Exception::class)
suspend fun ApkArchive.openDex(
    path: String = "classes.dex",
    headerOffset: Long = 0,
    limits: DexLimits = DexLimits(),
): ParseResult<DexView> = parse {
    val entry = requireEntry(path)
    dexInput(entry).dexView(entry.size, headerOffset, limits, this)
}

/** Result-returning counterpart to Apk.tryOpen. Dex.open remains source compatible. */
suspend fun Dex.tryOpen(bytes: ByteArray, headerOffset: Long = 0, limits: DexLimits = DexLimits()) =
    open(bytes, headerOffset, limits)

@Throws(Exception::class)
suspend fun Dex.openOrThrow(bytes: ByteArray, headerOffset: Long = 0, limits: DexLimits = DexLimits()) =
    tryOpen(bytes, headerOffset, limits).getOrThrow()

/**
 * Visit all logical DEX files in a caller-owned byte array. Each view expires when the
 * callback returns. Only the first [byteCount] bytes are visible, even if the caller reuses
 * a larger buffer. A malformed later header leaves earlier visits in a partial result.
 * For legacy single-header files, [allowTrailingData] can tolerate an opaque tail included
 * in file_size. All offsets remain bounded by the declared data end. No tail is parsed as code.
 */
@Throws(Exception::class)
suspend fun Dex.visitFiles(
    bytes: ByteArray,
    limits: DexLimits = DexLimits(),
    maxFiles: Int = 1024,
    byteCount: Int = bytes.size,
    allowTrailingData: Boolean = false,
    visit: suspend (DexView) -> DexFileVisit,
): ParseResult<DexFilesVisited> = parse { issues ->
    require(maxFiles > 0)
    require(byteCount in 0..bytes.size)
    val size = byteCount.toLong()
    val limit = if (allowTrailingData && byteCount >= 112) {
        // Read just the section bounds here. DexReader validates the complete header below.
        val h = BinaryReader(bytes, size = byteCount)
        h.seek(36)
        if (h.readU32Le() == 112L) {
            h.seek(104)
            val end = h.readU32Le() + h.readU32Le()
            require(end in 112..size) { "Invalid DEX data end" }
            end
        } else size
    } else size
    val input = MemoryInput(bytes, limit.toInt())
    val context = currentCoroutineContext()
    var offset = 0L
    var logical = 0
    var stopped = false
    do {
        context.ensureActive()
        val view = try {
            if (logical >= maxFiles) throw BudgetExceeded(Limit.ENTRIES)
            val reader = DexReader(input, limit, size)
            DexView(DexAccess(reader, reader.header(offset), limits), null, ResidentIntArrays)
        } catch (error: Exception) {
            if (logical == 0) throw error
            issues += error.asIssue()
            break
        }
        view.use {
            logical++
            stopped = userCallback { visit(it) } == DexFileVisit.STOP
            offset += it.header.fileSize
        }
        context.ensureActive()
    } while (!stopped && offset < size)
    DexFilesVisited(1, logical, stopped)
}
