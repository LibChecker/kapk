package io.github.libchecker.kapk

import io.github.libchecker.kapk.io.ArchiveSource
import io.github.libchecker.kapk.io.BufferedArchiveSource
import io.github.libchecker.kapk.io.BudgetExceeded
import io.github.libchecker.kapk.io.InflateTarget
import io.github.libchecker.kapk.io.Limit
import io.github.libchecker.kapk.io.ReadBudget
import io.github.libchecker.kapk.io.ReadSession
import io.github.libchecker.kapk.io.checkRange
import io.github.libchecker.kapk.io.inflateBytes
import io.github.libchecker.kapk.zip.ZipArchive
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** The source must return exactly count bytes and remain unchanged until the archive closes. */
interface RandomAccessSource {
    val size: Long
    suspend fun readAt(offset: Long, count: Int): ByteArray
}

data class ApkOptions(
    val inputBytes: Long = 512L * 1024 * 1024,
    val outputBytes: Long = 256L * 1024 * 1024,
    val maxEntries: Int = 250_000,
    val maxNameBytes: Long = 16L * 1024 * 1024,
    val maxManifestBytes: Int = 16 * 1024 * 1024,
    val maxBufferBytes: Int = 64 * 1024 * 1024,
    val selective: Boolean = false,
    val maxNestedApks: Int = 128,
    val maxArchiveDepth: Int = 2,
    /** Maximum number of complete manifest projections retained per archive. Zero disables caching. */
    val maxManifestCacheEntries: Int = 2,
) {
    init {
        require(maxNestedApks >= 0 && maxArchiveDepth >= 0 && maxManifestCacheEntries >= 0)
        require(inputBytes >= 0 && outputBytes >= 0 && maxEntries >= 0 && maxNameBytes >= 0)
        require(maxManifestBytes in 0..(16 * 1024 * 1024) && maxBufferBytes >= 0)
    }
}

object Apk {
    /** Also available to Swift, where Kotlin default arguments are not exposed. */
    val defaultOptions = ApkOptions()

    /** Borrows the array for the lifetime of the archive. */
    @Throws(Exception::class)
    suspend fun open(bytes: ByteArray, options: ApkOptions = defaultOptions): ApkArchive =
        openOwned(bytes.source(), options)

    /** The caller closes the input. Custom inputs buffer at most maxBufferBytes per compressed range. */
    @Throws(Exception::class)
    suspend fun borrow(input: RandomAccessSource, options: ApkOptions = defaultOptions): ApkArchive =
        openOwned(BorrowedSource(input, options.maxBufferBytes), options)

    suspend fun tryOpen(bytes: ByteArray, options: ApkOptions = defaultOptions): ParseResult<ApkArchive> =
        parse { open(bytes, options) }

    suspend fun tryBorrow(input: RandomAccessSource, options: ApkOptions = defaultOptions): ParseResult<ApkArchive> =
        parse { borrow(input, options) }

    suspend fun inspect(bytes: ByteArray, options: ApkOptions = defaultOptions) = manifest(bytes, options = options)

    suspend fun manifest(
        bytes: ByteArray,
        query: ManifestQuery = ManifestQuery.Basic,
        options: ApkOptions = defaultOptions,
    ) = tryOpen(bytes, options.copy(selective = true)).readOnce(query)

    suspend fun identity(bytes: ByteArray, options: ApkOptions = defaultOptions) =
        manifest(bytes, ManifestQuery.Identity, options).map { it.identity }

    suspend fun inspect(input: RandomAccessSource, options: ApkOptions = defaultOptions) = manifest(input, options = options)

    suspend fun manifest(
        input: RandomAccessSource,
        query: ManifestQuery = ManifestQuery.Basic,
        options: ApkOptions = defaultOptions,
    ) = tryBorrow(input, options.copy(selective = true)).readOnce(query)

    suspend fun identity(input: RandomAccessSource, options: ApkOptions = defaultOptions) =
        manifest(input, ManifestQuery.Identity, options).map { it.identity }

    internal suspend fun openOwned(
        source: ArchiveSource,
        options: ApkOptions,
        budget: ReadBudget = ReadBudget(options.inputBytes, options.outputBytes),
        depth: Int = 0,
    ): ApkArchive {
        try {
            val session = ReadSession(
                source, budget, pageSize = if (options.selective) 16384 else 65536,
                bulkLimit = if (depth == 0) options.maxBufferBytes else 0,
            )
            val zip = ZipArchive.open(session.root, options.maxEntries, options.maxNameBytes)
            return ApkArchive(source, session, zip, options, depth)
        } catch (failure: Throwable) {
            source.close()
            if (failure is Exception) throw ApkException(failure.asIssue(), failure)
            throw failure
        }
    }
}

private fun ByteArray.source(): ArchiveSource = object : BufferedArchiveSource {
    override suspend fun readInto(offset: Long, destination: ByteArray, count: Int) {
        checkRange(size, offset, count.toLong())
        copyInto(destination, 0, offset.toInt(), offset.toInt() + count)
    }

    override val size = this@source.size.toLong()
    override suspend fun readAt(offset: Long, count: Int): ByteArray {
        checkRange(size, offset, count.toLong())
        return copyOfRange(offset.toInt(), offset.toInt() + count)
    }

    override suspend fun inflateTo(offset: Long, count: Long, emit: suspend (ByteArray) -> Unit) {
        checkRange(size, offset, count)
        inflateBytes(this@source, offset.toInt(), count.toInt(), emit)
    }

    override fun close() = Unit
}

private class BorrowedSource(
    private val input: RandomAccessSource,
    private val limit: Int,
) : ArchiveSource {
    private val lock = Mutex()
    override val size = input.size

    override suspend fun readAt(offset: Long, count: Int): ByteArray = lock.withLock {
        currentCoroutineContext().ensureActive()
        checkRange(size, offset, count.toLong())
        input.readAt(offset, count).also {
            if (it.size != count) throw ApkException(ParseIssue(IssueKind.IO, "Short read at $offset"))
        }
    }

    override suspend fun inflateTo(offset: Long, count: Long, emit: suspend (ByteArray) -> Unit) {
        if (count > limit) throw BudgetExceeded(Limit.WINDOW)
        inflateBytes(readAt(offset, count.toInt()), 0, count.toInt(), emit)
    }

    override fun close() = Unit
}

class ApkArchive internal constructor(
    private val source: ArchiveSource,
    internal val session: ReadSession,
    internal val zip: ZipArchive,
    internal val options: ApkOptions,
    private val depth: Int,
) : AutoCloseable {
    private var closed = false
    private val manifests = ManifestCache(options.maxManifestCacheEntries)
    val resources = ApkResources(this)

    internal val supportsReadAhead: Boolean get() = depth == 0 && source is BufferedArchiveSource

    internal fun checkOpen() = check(!closed) { "Archive closed" }

    private suspend fun lookup(name: String): ApkEntry? {
        checkOpen()
        currentCoroutineContext().ensureActive()
        return if (options.selective) zip.find(name) else zip.index().find(name)
    }

    internal suspend fun requireEntry(name: String): ApkEntry =
        lookup(name) ?: throw ApkException(ParseIssue(IssueKind.MISSING, "Missing entry: $name"))

    /** Builds the shared directory index. Duplicates retain their individual ordinals. */
    @Throws(Exception::class)
    suspend fun entries(): ParseResult<List<ApkEntry>> = parse {
        checkOpen()
        zip.index().entries
    }

    /** Complete(null) means absent. Duplicate names produce an AMBIGUOUS issue. */
    @Throws(Exception::class)
    suspend fun entry(name: String): ParseResult<ApkEntry?> = parse { lookup(name) }

    @Throws(Exception::class)
    suspend fun containsEntry(name: String): ParseResult<Boolean> = entry(name).map { it != null }

    /** With selective reads, retain only matches until entries() builds the full index. */
    @Throws(Exception::class)
    suspend fun findEntries(predicate: (ApkEntry) -> Boolean): ParseResult<List<ApkEntry>> = parse {
        matchingEntries { userCallback { predicate(it) } }
    }

    /** Offset of the first stored or compressed byte, relative to this archive. */
    @Throws(Exception::class)
    suspend fun dataOffset(entry: ApkEntry): ParseResult<Long> = parse {
        checkOpen()
        zip.dataOffset(entry)
    }

    internal suspend fun nested(entry: ApkEntry): ApkArchive {
        checkOpen()
        if (depth >= options.maxArchiveDepth) throw BudgetExceeded(Limit.DEPTH)
        val child = if (entry.method == 0) {
            require(entry.compressedSize == entry.size)
            if (entry.flags and 0x41 != 0) throw UnsupportedOperationException("Encrypted APK member")
            val start = zip.dataOffset(entry)
            // Read the underlying range directly. The child session charges the shared budget once.
            object : ArchiveSource {
                override val size = entry.size
                override suspend fun readAt(offset: Long, count: Int): ByteArray {
                    checkOpen()
                    checkRange(size, offset, count.toLong())
                    return source.readAt(start + offset, count)
                }

                override suspend fun inflateTo(offset: Long, count: Long, emit: suspend (ByteArray) -> Unit) {
                    checkOpen()
                    checkRange(size, offset, count)
                    source.inflateTo(start + offset, count, emit)
                }

                override suspend fun inflateInto(offset: Long, count: Long, target: InflateTarget) {
                    checkOpen()
                    checkRange(size, offset, count)
                    source.inflateInto(start + offset, count, target)
                }

                override fun close() = Unit
            }
        } else {
            zip.readBytes(entry, options.maxBufferBytes, bulk = false).source()
        }
        return Apk.openOwned(child, options, session.budget, depth + 1)
    }

    @Throws(Exception::class)
    suspend fun readEntry(name: String): ParseResult<ByteArray> = parse {
        zip.readBytes(requireEntry(name), options.maxBufferBytes)
    }

    @Throws(Exception::class)
    suspend fun readEntry(entry: ApkEntry): ParseResult<ByteArray> = parse {
        checkOpen()
        zip.readBytes(entry, options.maxBufferBytes)
    }

    /** The sink may see a prefix before a failure. Only completion confirms size and CRC. */
    @Throws(Exception::class)
    suspend fun readEntryTo(name: String, emit: suspend (ByteArray) -> Unit): ParseResult<Unit> =
        parse { requireEntry(name) }.flatMap { readEntryTo(it, emit) }

    @Throws(Exception::class)
    suspend fun readEntryTo(entry: ApkEntry, emit: suspend (ByteArray) -> Unit): ParseResult<Unit> = parse {
        checkOpen()
        zip.readTo(entry) { chunk -> userCallback { emit(chunk) } }
    }

    @Throws(Exception::class)
    suspend fun readManifest(query: ManifestQuery = ManifestQuery.Basic): ParseResult<ApkManifest> =
        readManifest(query, null)

    internal suspend fun readManifest(query: ManifestQuery, entry: ApkEntry?): ParseResult<ApkManifest> {
        checkOpen()
        return manifests.read(query) {
            parse { issues ->
                val manifest = entry ?: requireEntry("AndroidManifest.xml")
                val bytes = zip.readBytes(manifest, minOf(options.maxManifestBytes, options.maxBufferBytes))
                ManifestReader(query, issues).read(bytes)
            }
        }
    }

    /** Finish all queries before closing. */
    override fun close() {
        if (closed) return
        closed = true
        manifests.clear()
        resources.clear()
        zip.clearIndex()
        session.close()
        source.close()
    }
}

internal suspend fun ParseResult<ApkArchive>.readOnce(query: ManifestQuery): ParseResult<ApkManifest> =
    flatMap { archive -> archive.use { it.readManifest(query) } }
