package io.github.libchecker.kapk

import io.github.libchecker.kapk.io.FileArchiveSource
import java.io.File
import kotlin.concurrent.thread
import okio.FileHandle
import okio.FileSystem
import okio.ForwardingFileSystem
import okio.Path
import okio.Path.Companion.toPath

/** Count bytes returned to Okio, including inflater input read ahead, in an untimed pass. */
internal class ReadMeter : ForwardingFileSystem(FileSystem.SYSTEM) {
    private val caller = Thread.currentThread()
    private var midpoint = -1L
    var bytes = 0L
        private set
    var midpointReads = 0
        private set
    var workerReads = false
        private set

    suspend fun open(file: File, options: ApkOptions): ApkArchive {
        val apk = Apk.openOwned(FileArchiveSource(this, file.path.toPath()), options)
        val directory = apk.zip.directory
        midpoint = directory.offset + directory.size / 2
        return apk
    }

    @Synchronized
    private fun record(offset: Long, count: Int) {
        if (count <= 0) return
        bytes += count
        if (offset <= midpoint && midpoint < offset + count) midpointReads++
        if (Thread.currentThread() !== caller) workerReads = true
    }

    override fun openReadOnly(file: Path): FileHandle {
        val delegate = super.openReadOnly(file)
        return object : FileHandle(false) {
            override fun protectedSize() = delegate.size()
            override fun protectedClose() = delegate.close()
            override fun protectedRead(fileOffset: Long, array: ByteArray, arrayOffset: Int, byteCount: Int): Int =
                delegate.read(fileOffset, array, arrayOffset, byteCount).also { record(fileOffset, it) }

            override fun protectedWrite(fileOffset: Long, array: ByteArray, arrayOffset: Int, byteCount: Int) =
                error("Read only")
            override fun protectedFlush() = error("Read only")
            override fun protectedResize(size: Long) = error("Read only")
        }
    }
}

private fun heap(): Long = Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() }

private suspend fun peakHeap(block: suspend () -> Unit): Long {
    Runtime.getRuntime().gc()
    val base = heap()
    var peak = base
    val sampler = thread {
        try {
            while (!Thread.currentThread().isInterrupted) {
                peak = maxOf(peak, heap())
                Thread.sleep(2)
            }
        } catch (_: InterruptedException) {
            // End sampling after the query.
        }
    }
    try {
        block()
    } finally {
        sampler.interrupt()
        sampler.join()
    }
    return maxOf(peak, heap()) - base
}

internal class MarketCase(
    val name: String,
    val expected: Any,
    val normalize: (Any) -> Any = { it },
    val read: suspend () -> Any,
)

internal suspend fun measure(
    key: String,
    cases: List<MarketCase>,
    warmups: Int,
    samples: Int,
    allocated: () -> Long,
) {
    val latency = Array(cases.size) { LongArray(samples) }
    val allocation = Array(cases.size) { LongArray(samples) }
    // Alternate directions and rotate the first operation every two rounds.
    repeat(warmups + samples) { round ->
        for (slot in cases.indices) {
            val position = if (round % 2 == 0) slot else cases.lastIndex - slot
            val index = if (cases.size == 2) position else (round / 2 + position) % cases.size
            val case = cases[index]
            val before = allocated()
            val start = System.nanoTime()
            val actual = case.read()
            val elapsed = System.nanoTime() - start
            val delta = allocated() - before
            check(case.normalize(actual) == case.expected) { "Result changed for $key ${case.name}" }
            if (round >= warmups) {
                latency[index][round - warmups] = elapsed
                allocation[index][round - warmups] = delta
            }
        }
    }
    for ((index, case) in cases.withIndex()) {
        val times = latency[index].sorted()
        val bytes = allocation[index].sorted()
        val peak = peakHeap { check(case.normalize(case.read()) == case.expected) }
        println("MARKET time $key ${case.name} warm=$warmups n=$samples " +
            "p50ns=${times[samples / 2]} p95ns=${times[(samples * 95 - 1) / 100]} " +
            "alloc=${bytes[samples / 2]} heap=$peak")
    }
}
