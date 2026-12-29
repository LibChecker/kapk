package io.github.libchecker.kapk

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/** A single sequential consumer. Only a read returning -1 confirms size and CRC. */
class ApkEntryReader internal constructor(
    private val archive: ApkArchive,
    entry: ApkEntry,
    scope: CoroutineScope,
) {
    private var closed = false
    private var chunk = byteArrayOf()
    private var position = 0
    private val chunks = Channel<ByteArray>()
    private val advance = Channel<Unit>(1)

    // Pause inside the inflater until the next block is requested, including before CRC verification.
    private val producer = scope.launch(start = CoroutineStart.LAZY) {
        try {
            archive.zip.readTo(entry, prefix = true) { bytes ->
                if (bytes.isNotEmpty()) {
                    chunks.send(bytes)
                    advance.receive()
                }
            }
        } catch (failure: Exception) {
            chunks.close(failure)
        }
    }.also { job -> job.invokeOnCompletion { chunks.close(it) } }

    internal fun checkOpen() {
        check(!closed) { "Entry reader closed" }
        archive.checkOpen()
    }

    internal val available get() = chunk.size - position

    internal fun copyBuffered(target: ByteArray, offset: Int, count: Int): Int {
        val n = minOf(count, available)
        chunk.copyInto(target, offset, position, position + n)
        position += n
        return n
    }

    /** Returns zero for an empty request. Failures may follow already delivered bytes. */
    @Throws(Exception::class)
    suspend fun read(target: ByteArray, offset: Int = 0, count: Int = target.size - offset): Int {
        checkOpen()
        require(offset >= 0 && count >= 0 && offset <= target.size - count)
        currentCoroutineContext().ensureActive()
        if (count == 0) return 0
        if (available == 0) {
            if (!producer.start()) advance.trySend(Unit)
            val next = try {
                chunks.receiveCatching()
            } catch (cancelled: CancellationException) {
                // A paired send can already have advanced the inflater. Never resume past a lost block.
                close()
                throw cancelled
            }
            next.exceptionOrNull()?.let {
                if (it !is Exception) throw it
                throw ApkException(it.asIssue(), it)
            }
            chunk = next.getOrNull() ?: return -1
            position = 0
        }
        return copyBuffered(target, offset, count)
    }

    internal fun close() {
        closed = true
        chunk = byteArrayOf()
        position = 0
        producer.cancel()
    }

    internal suspend fun join() = producer.join()
}

/** The reader is valid only inside [block]. Returning early releases the inflater without draining it. */
@Throws(Exception::class)
suspend fun <T> ApkArchive.withEntryReader(entry: ApkEntry, block: suspend (ApkEntryReader) -> T): T =
    coroutineScope {
        checkOpen()
        zip.requireOwned(entry)
        val reader = ApkEntryReader(this@withEntryReader, entry, this)
        try {
            block(reader)
        } finally {
            reader.close()
        }
    }
