package dev.kapk.probe

import android.os.Debug
import android.os.Process
import io.github.libchecker.kapk.*
import java.io.File
import java.util.zip.ZipFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking

/** Run only with -Pbenchmark. Keep timing outside result equality and byte comparisons. */
object Benchmark {
    private val markers = dexScanQuery {
        group("initializer") { className("androidx.startup.InitializationProvider") }
        poolString("Lkotlin/Metadata;")
        stringPrefix("~~R8{")
        stringPrefix("~~D8{")
    }

    private val mixed = dexScanQuery {
        group("encoding") { string("UTF-8") }
        group("method") { calls("java.lang.String", "equals", "java.lang.Object") }
        group("sameClass") {
            classPrefix("androidx.")
            string("UTF-8")
            calls("java.lang.String", "getBytes", "java.lang.String")
        }
        annotations("kotlin.Metadata") { elements("mv") }
        stringPrefix("~~D8{")
        stringPrefix("~~R8{")
    }

    private fun allocated() = Debug.getRuntimeStat("art.gc.bytes-allocated").toLong()
    private fun highWater() = File("/proc/self/status").useLines { lines ->
        lines.first { it.startsWith("VmHWM:") }.filter { it.isDigit() }.toLong()
    }

    // Include a sample only after observing real native work on the scan thread.
    private suspend fun cancel(file: File, count: Int) = coroutineScope {
        val baseline = decoded()
        var samples = 0
        Apk.open(file, ApkOptions(outputBytes = 4L shl 30, inputBytes = 4L shl 30)).use { apk ->
            val name = apk.dexFiles().getOrThrow().maxBy { it.header.fileSize }.path
            repeat(count * 3) {
                if (samples >= count) return@repeat
                val started = CompletableDeferred<Thread>()
                val before = decoded()
                val read = async(Dispatchers.Default) {
                    started.complete(Thread.currentThread())
                    apk.readEntry(name).getOrThrow()
                }
                val worker = started.await()
                while (read.isActive) {
                    if (worker.stackTrace.any { frame ->
                            frame.isNativeMethod && frame.className.endsWith(".NativeBridge") &&
                                frame.methodName == "inflate"
                        }) {
                        val signal = CancellationException("interrupted native inflation")
                        val start = System.nanoTime()
                        read.cancel(signal)
                        read.join()
                        val elapsed = System.nanoTime() - start
                        if (read.isCancelled && decoded() == before) {
                            try {
                                read.await()
                                error("Cancelled read completed")
                            } catch (e: CancellationException) {
                                check(e.message == signal.message)
                            }
                            samples++
                            println("CANCEL $samples $elapsed")
                        }
                        break
                    }
                    Thread.sleep(1)
                }
                if (!read.isCancelled) read.await()
            }
            check(samples == count) { "Only $samples native cancellations observed" }
            apk.readEntry(name).getOrThrow()
            check(decoded() > baseline)
        }
    }

    @JvmStatic fun main(args: Array<String>) = runBlocking {
        val (path, mode, order, repetitions) = args
        val file = File(path)
        if (mode == "cancel") {
            cancel(file, repetitions.toInt())
            println("DONE")
            return@runBlocking
        }
        val options = ApkOptions(outputBytes = 512L * 1024 * 1024)
        val files = Apk.open(file, options).use { it.dexFiles().getOrThrow() }
        val largest = files.maxOf { it.header.fileSize }.toInt()
        val fallback = options.copy(maxBufferBytes = largest)
        val query = when (mode) {
            "markers" -> markers
            "mixed" -> mixed
            else -> error("Unknown query")
        }

        suspend fun read(enabled: Boolean, round: Int): DexArchiveResult {
            val before = decoded()
            val a = allocated()
            val cpu = Process.getElapsedCpuTime()
            val t = System.nanoTime()
            val result = Apk.open(file, if (enabled) options else fallback).use {
                it.scanDex(query).getOrThrow()
            }
            val elapsed = System.nanoTime() - t
            val used = Process.getElapsedCpuTime() - cpu
            val bytes = allocated() - a
            val calls = decoded() - before
            check(!result.visited.stopped && result.files.map { it.file } == files)
            check(if (enabled) calls > 0 else calls == 0L) { "Unexpected native calls: $calls" }
            println("TIME $mode $round $enabled $elapsed $used $bytes $calls")
            return result
        }

        if (order == "verify") {
            ZipFile(file).use { zip ->
                Apk.open(file, options).use { apk ->
                    for (dex in files) {
                        val data = apk.readEntry(dex.path).getOrThrow()
                        zip.getInputStream(zip.getEntry(dex.path)).use { check(data.contentEquals(it.readBytes())) }
                    }
                }
            }
            println("VERIFIED ${files.size} ${decoded()} ${files.sumOf { it.header.fileSize }}")
        } else if (order == "memory") {
            val enabled = repetitions.toBooleanStrict()
            repeat(3) { read(enabled, it) }
            println("MEMORY ${highWater()} ${Debug.getPss()}")
        } else {
            require(order == "AB" || order == "BA")
            val expected = read(false, -4)
            repeat(repetitions.toInt() + 3) { n ->
                for (variant in if (n % 2 == 0) order else order.reversed()) {
                    check(expected == read(variant == 'B', n - 3))
                }
            }
        }
        println("DONE")
    }
}
