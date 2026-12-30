package io.github.libchecker.kapk.zip

import io.github.libchecker.kapk.ApkEntry
import io.github.libchecker.kapk.ApkException
import io.github.libchecker.kapk.IssueKind
import io.github.libchecker.kapk.ParseIssue
import io.github.libchecker.kapk.io.BinaryReader
import io.github.libchecker.kapk.io.BlockInflater
import io.github.libchecker.kapk.io.BlockReader
import io.github.libchecker.kapk.io.BoundedSource
import io.github.libchecker.kapk.io.BudgetExceeded
import io.github.libchecker.kapk.io.InflateWorkspace
import io.github.libchecker.kapk.io.Limit
import io.github.libchecker.kapk.io.ReadRange
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class AmbiguousEntry(name: String) : Exception("Duplicate ZIP entry: $name")

internal class EntryIndex(
    val entries: List<ApkEntry>,
    private val byName: Map<String, ApkEntry>,
    private val duplicates: Set<String>,
) {
    fun find(name: String): ApkEntry? {
        if (name in duplicates) throw AmbiguousEntry(name)
        return byName[name]
    }
}

/** Borrows the read session. The caller keeps it open for all queries. */
internal class ZipArchive private constructor(
    private val source: BoundedSource,
    val directory: ZipDirectory,
    private val maxNameBytes: Long,
) {
    private val owner = Any()
    private val lock = Mutex()
    private var complete: EntryIndex? = null

    companion object {
        suspend fun open(
            source: BoundedSource,
            maxEntries: Int = 250_000,
            maxNameBytes: Long = 16L * 1024 * 1024,
        ): ZipArchive {
            require(maxEntries >= 0 && maxNameBytes >= 0)
            val directory = source.readDirectory()
            if (directory.count > maxEntries) throw BudgetExceeded(Limit.ENTRIES)
            return ZipArchive(source, directory, maxNameBytes)
        }
    }

    internal fun requireOwned(entry: ApkEntry) {
        require(entry.owner === owner) { "Foreign ZIP entry" }
    }

    internal fun clearIndex() {
        complete = null
    }

    suspend fun index(): EntryIndex = lock.withLock {
        val context = currentCoroutineContext()
        context.ensureActive()
        complete?.let { return it }
        val capacity = minOf(directory.count, 4096L).toInt()
        val names = HashMap<String, ApkEntry>(capacity)
        val duplicates = mutableSetOf<String>()
        val entries = buildList(capacity) {
            directory.scan(source, owner, maxNameBytes) { entry ->
                add(entry)
                val name = entry.name
                if (name != null && names.put(name, entry) != null) duplicates.add(name)
            }
        }
        val index = EntryIndex(entries, names, duplicates)
        context.ensureActive()
        complete = index
        index
    }

    suspend fun find(name: String): ApkEntry? {
        val cached = lock.withLock { complete }
        if (cached != null) return cached.find(name)
        var match: ApkEntry? = null
        directory.scan(source, owner, maxNameBytes, name.encodeToByteArray()) { entry ->
            if (entry.name == name) {
                if (match != null) throw AmbiguousEntry(name)
                match = entry
            }
        }
        return match
    }

    /** Scan without retaining unrelated entries. A failed scan never publishes a partial index. */
    suspend fun select(
        prefixes: List<ByteArray>? = null,
        suffix: ByteArray? = null,
        include: (ApkEntry) -> Boolean,
    ): List<ApkEntry> {
        val cached = lock.withLock { complete }
        val context = currentCoroutineContext()
        val selected = mutableListOf<ApkEntry>()
        val visit: (ApkEntry) -> Unit = {
            context.ensureActive()
            if (include(it)) selected.add(it)
        }
        if (cached == null) directory.scan(source, owner, maxNameBytes, prefixes = prefixes, suffix = suffix, visit = visit)
        else cached.entries.forEach(visit)
        context.ensureActive()
        return selected
    }

    /** Borrow a complete index if present. Never publish a filtered scan as an index. */
    suspend fun candidates(prefixes: List<ByteArray>): List<ApkEntry> {
        val cached = lock.withLock { complete }
        if (cached != null) return cached.entries
        return buildList {
            directory.scan(source, owner, maxNameBytes, prefixes = prefixes) { add(it) }
        }
    }

    fun headers(entries: List<ApkEntry>, limit: Int, probePayload: Boolean = false): LocalHeaders? =
        if (source.supportsRanges && entries.size > 1 && limit > 0) {
            LocalHeaders(entries, minOf(limit, 256 * 1024), probePayload)
        } else null

    /** Scoped to a single ordered list. The next read replaces the previous batch. */
    inner class LocalHeaders(
        private val entries: List<ApkEntry>,
        private val limit: Int,
        private val probePayload: Boolean,
    ) {
        private var end = 0
        private var data: BinaryReader? = null

        suspend fun next(index: Int): BinaryReader? {
            if (index >= end) {
                data = null
                val ranges = mutableListOf<ReadRange>()
                var remaining = limit
                var headroom = 0L
                end = index
                while (end < entries.size && ranges.size < 64) {
                    val item = entries[end]
                    val length = 30 + item.rawLength
                    if (length > remaining || length > source.maxWindowBytes ||
                        item.localHeaderOffset > directory.offset - length) break
                    // Tight budgets must be spent in directory order, including payloads and descriptors.
                    val payload = if (probePayload) item.compressedSize else 0L
                    val allowance = 3L * source.maxWindowBytes
                    if (payload > Long.MAX_VALUE - headroom - allowance) break
                    headroom += payload + allowance
                    ranges.add(ReadRange(item.localHeaderOffset, length))
                    remaining -= length
                    end++
                }
                if (ranges.size < 2) return null
                data = source.batch(ranges, headroom)
            }
            return data?.readWindow(30 + entries[index].rawLength)
        }
    }

    suspend fun dataOffset(entry: ApkEntry, prefetched: BinaryReader? = null): Long {
        requireOwned(entry)
        val at = entry.localHeaderOffset
        // A header probe should not prefetch an entire 64 KiB page of the payload.
        val local = source.slice(at, minOf(4096L, directory.offset - at))
        val header = prefetched ?: local.field(0, 30)
        require(header.readU32Le() == 0x04034b50L) { "Invalid local header" }
        header.skip(2)
        require(header.readU16Le() == entry.flags && header.readU16Le() == entry.method)
        header.skip(4)
        val crc = header.readU32Le()
        val compressed = header.readU32Le()
        val plain = header.readU32Le()
        val nameLength = header.readU16Le()
        val extraLength = header.readU16Le()
        val start = at + 30
        require(nameLength + extraLength <= directory.offset - start)
        val offset = start + nameLength + extraLength
        require(entry.compressedSize <= directory.offset - offset)
        require(nameLength == entry.rawLength)
        val name = prefetched ?: if (30 + nameLength <= local.size) local.field(30, nameLength)
        else source.field(start, nameLength)
        require(entry.matches(name.readBytes(nameLength)))
        if (entry.flags and 8 == 0) {
            require(crc == entry.crc32)
            if (plain == MAX32 || compressed == MAX32) {
                val extra = ExtraFields.read(source.field(start + nameLength, extraLength))
                require(extra.expand(plain) == entry.size && extra.expand(compressed) == entry.compressedSize)
            } else {
                require(plain == entry.size && compressed == entry.compressedSize)
            }
        } else {
            checkDescriptor(entry, offset + entry.compressedSize, plain == MAX32 || compressed == MAX32)
        }
        return offset
    }

    private suspend fun checkDescriptor(entry: ApkEntry, at: Long, local64: Boolean) {
        val wide = entry.wideDescriptor || local64
        val length = if (wide) 20 else 12
        val available = directory.offset - at
        require(available >= length)
        val data = source.field(at, minOf(available, length + 4L).toInt())
        fun matches(): Boolean {
            if (data.remaining < length || data.readU32Le() != entry.crc32) return false
            fun size() = if (wide) data.readU64Le() else data.readU32Le().toULong()
            return size() == entry.compressedSize.toULong() && size() == entry.size.toULong()
        }
        if (matches()) return
        data.seek(0)
        require(data.readU32Le() == 0x08074b50L && matches()) { "Invalid data descriptor" }
    }

    suspend fun storedDataOffset(entry: ApkEntry, header: BinaryReader? = null): Long {
        require(entry.method == 0 && entry.compressedSize == entry.size)
        if (entry.flags and 0x41 != 0) throw UnsupportedOperationException("Encrypted ZIP entry")
        return dataOffset(entry, header)
    }

    /** Random access for stored entries. A slice alone does not certify the CRC. */
    suspend fun storedSource(entry: ApkEntry, header: BinaryReader? = null): BoundedSource =
        source.slice(storedDataOffset(entry, header), entry.size)

    suspend fun readBytes(entry: ApkEntry, limit: Int, bulk: Boolean = true): ByteArray {
        require(entry.owner === owner && limit >= 0)
        if (entry.size > limit) throw BudgetExceeded(Limit.WINDOW)
        val result = ByteArray(entry.size.toInt())
        if (entry.isDeflated) {
            (if (bulk) InflateWorkspace() else null).use { readDeflated(entry, result, it) }
            return result
        }
        if (entry.flags and 0x41 != 0) throw UnsupportedOperationException("Encrypted ZIP entry")
        if (!entry.isStored) throw UnsupportedOperationException("ZIP compression method ${entry.method}")
        val data = storedSource(entry)
        val crc = crc32()
        val context = currentCoroutineContext()
        var cursor = 0
        // A page-aligned end avoids both cross-page windows and temporary callback arrays.
        while (cursor < result.size) {
            context.ensureActive()
            val n = minOf(result.size - cursor, data.bytesInPage(cursor.toLong()))
            data.window(cursor.toLong(), n).readInto(result, cursor, n)
            crc.update(result, cursor, n)
            cursor += n
        }
        context.ensureActive()
        verify(entry, cursor.toLong(), crc.value)
        return result
    }

    /** The caller owns the array and may reuse it only after all consumers finish. */
    suspend fun readDeflated(entry: ApkEntry, bytes: ByteArray, workspace: InflateWorkspace?) {
        require(entry.owner === owner && entry.isDeflated && entry.size <= bytes.size)
        if (entry.flags and 0x41 != 0) throw UnsupportedOperationException("Encrypted ZIP entry")
        val checksum = crc32()
        val count = source.inflateInto(dataOffset(entry), entry.compressedSize, bytes, entry.size.toInt(), workspace) { at, n ->
            checksum.update(bytes, at, n)
        }
        verify(entry, count.toLong(), checksum.value)
    }

    internal fun verify(entry: ApkEntry, delivered: Long, crc: Long) {
        if (delivered != entry.size || crc != entry.crc32) {
            throw ApkException(ParseIssue(IssueKind.INTEGRITY, "ZIP size or CRC mismatch"))
        }
    }

    /** The caller can stop early. Only a complete traversal drains and verifies the entry. */
    suspend fun readBlocks(
        entry: ApkEntry,
        inflater: BlockInflater,
        buffer: ByteArray,
        visit: suspend (BlockReader) -> Boolean,
    ): Boolean {
        require(entry.owner === owner && entry.isDeflated)
        if (entry.flags and 0x41 != 0) throw UnsupportedOperationException("Encrypted ZIP entry")
        val crc = crc32()
        var delivered = 0L
        return inflater.inflate(dataOffset(entry), entry.compressedSize) { input ->
            val reader = BlockReader { bytes ->
                val count = input.read(bytes)
                require(count <= entry.size - delivered) { "ZIP entry exceeds declared size" }
                crc.update(bytes, 0, count)
                delivered += count
                count
            }
            if (!visit(reader)) return@inflate false
            while (reader.read(buffer) != 0) currentCoroutineContext().ensureActive()
            verify(entry, delivered, crc.value)
            true
        }
    }

    /** Verify size and CRC only after all output has been consumed successfully. */
    suspend fun readTo(
        entry: ApkEntry,
        header: BinaryReader? = null,
        prefix: Boolean = false,
        emit: suspend (ByteArray) -> Unit,
    ) {
        require(entry.owner === owner)
        if (entry.flags and 0x41 != 0) throw UnsupportedOperationException("Encrypted ZIP entry")
        if (entry.method != 0 && entry.method != 8) {
            throw UnsupportedOperationException("ZIP compression method ${entry.method}")
        }
        val crc = crc32()
        var delivered = 0L
        suspend fun consume(bytes: ByteArray) {
            require(bytes.size <= entry.size - delivered) { "ZIP entry exceeds declared size" }
            delivered += bytes.size
            crc.update(bytes)
            emit(bytes)
        }
        if (entry.method == 0) {
            val data = storedSource(entry, header)
            while (delivered < entry.size) {
                val n = minOf(entry.size - delivered, data.maxWindowBytes.toLong()).toInt()
                consume(data.window(delivered, n).readBytes(n))
            }
        } else {
            source.inflateTo(dataOffset(entry, header), entry.compressedSize, prefix, ::consume)
        }
        currentCoroutineContext().ensureActive()
        verify(entry, delivered, crc.value)
    }
}
