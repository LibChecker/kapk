package io.github.libchecker.kapk

import io.github.libchecker.kapk.binary.BinaryInput
import io.github.libchecker.kapk.binary.binaryInput
import io.github.libchecker.kapk.binary.dexInput
import io.github.libchecker.kapk.dex.DexAccess
import io.github.libchecker.kapk.dex.DexReader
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

/** A single-reader scope. Close it before its archive and use separate views for concurrent queries. */
class DexView internal constructor(access: DexAccess, private val owner: ApkArchive?) : AutoCloseable {
    val header = access.header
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

    @Throws(Exception::class)
    suspend fun methodAt(index: Int): ParseResult<DexMethod> = parse { access().method(index) }

    @Throws(Exception::class)
    suspend fun fieldAt(index: Int): ParseResult<DexField> = parse { access().field(index) }

    override fun close() {
        active = null
    }
}

internal suspend fun BinaryInput.dexView(size: Long, offset: Long, limits: DexLimits, owner: ApkArchive?): DexView {
    val file = DexReader(this, size)
    return DexView(DexAccess(file, file.header(offset), limits), owner)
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
