package io.github.libchecker.kapk

import android.app.Instrumentation
import android.os.Bundle
import android.os.Debug
import android.os.SystemClock
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.security.MessageDigest
import kotlin.concurrent.thread
import kotlin.test.assertEquals

/** Send paired numbers through the runner too. Busy devices can drop individual logcat lines. */
internal fun reportDex(message: String) {
    Log.i("KapkDex", message)
    val output = Bundle().apply {
        putString(Instrumentation.REPORT_KEY_STREAMRESULT, "\nKapkDex : $message\n")
    }
    InstrumentationRegistry.getInstrumentation().sendStatus(0, output)
}

internal fun fixedInput(): File {
    val context = InstrumentationRegistry.getInstrumentation().context
    val out = File(context.cacheDir, "reference.apk")
    val digest = MessageDigest.getInstance("SHA-256")
    val input = requireNotNull(DexMeasurements::class.java.getResourceAsStream("/kapk-input.bin")) {
        "Stage the fixed APK under build/dex-benchmark/resources/kapk-input.bin"
    }
    input.use { stream ->
        java.security.DigestInputStream(stream, digest).use { checked ->
            out.outputStream().use { checked.copyTo(it) }
        }
    }
    reportDex("input sha256=${digest.digest().toHexString()} bytes=${out.length()}")
    return out
}

/** Sample the process in a separate untimed pass. ART allocation counters are process-wide. */
internal class DexMeasurements(private val name: String, private val iterations: Int, private val warmups: Int) {
    private val runtime = Runtime.getRuntime()
    private fun heap() = runtime.totalMemory() - runtime.freeMemory()

    private fun allocated() = Debug.getRuntimeStat("art.gc.bytes-allocated").toLong()

    private suspend fun peak(expected: Long, read: suspend () -> Long): Long {
        runtime.gc()
        val base = heap()
        var highest = base
        val sample = thread {
            try {
                while (!Thread.currentThread().isInterrupted) {
                    highest = maxOf(highest, heap())
                    Thread.sleep(2)
                }
            } catch (_: InterruptedException) {
                // End the sampler immediately after the query.
            }
        }
        try {
            assertEquals(expected, read(), name)
        } finally {
            sample.interrupt()
            sample.join()
        }
        return maxOf(highest, heap()) - base
    }

    suspend fun compare(
        baseline: String,
        optimized: String,
        first: suspend () -> Long,
        second: suspend () -> Long,
    ) {
        val expected = first()
        assertEquals(expected, second(), name)
        val times = Array(2) { LongArray(iterations) }
        val allocations = Array(2) { LongArray(iterations) }
        repeat(warmups + iterations) { round ->
            for (side in 0..1) {
                val index = (round + side) % 2
                val operation = if (index == 0) first else second
                val before = allocated()
                val start = SystemClock.elapsedRealtimeNanos()
                val result = operation()
                val elapsed = SystemClock.elapsedRealtimeNanos() - start
                val delta = allocated() - before
                assertEquals(expected, result, name)
                if (round >= warmups) {
                    times[index][round - warmups] = elapsed
                    allocations[index][round - warmups] = delta
                }
            }
        }
        for (side in 0..1) {
            val label = if (side == 0) baseline else optimized
            val ns = times[side].sorted()
            val bytes = allocations[side].sorted()
            val growth = peak(expected, if (side == 0) first else second)
            reportDex("$name $label warm=$warmups n=$iterations p50ns=${ns[iterations / 2]} " +
                "p95ns=${ns[(iterations * 95 - 1) / 100]} alloc=${bytes[iterations / 2]} heapGrowth=$growth")
        }
    }
}
