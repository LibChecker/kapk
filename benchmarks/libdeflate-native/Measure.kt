package dev.kapk.sample

import io.github.libchecker.kapk.*
import io.github.libchecker.kapk.libdeflate.Libdeflate
import kotlin.time.TimeSource
import kotlinx.coroutines.runBlocking

/** Arguments are local APK paths in the same order as the device sample list. */
fun main(args: Array<String>) = runBlocking {
    require(args.size == 4)
    val options = ApkOptions(outputBytes = 512L * 1024 * 1024)
    val markers = dexScanQuery {
        group("initializer") { className("androidx.startup.InitializationProvider") }
        poolString("Lkotlin/Metadata;")
        stringPrefix("~~R8{")
        stringPrefix("~~D8{")
    }
    val mixed = dexScanQuery {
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
    for ((i, path) in args.withIndex()) {
        val headers = Apk.open(path, options).use { it.dexFiles().getOrThrow() }
        val fallback = options.copy(maxBufferBytes = headers.maxOf { it.header.fileSize }.toInt())
        Apk.open(path, options).use { accelerated ->
            Apk.open(path, fallback).use { system ->
                for (dex in headers) {
                    val original = system.readEntry(dex.path).getOrThrow()
                    check(original.contentEquals(accelerated.readEntry(dex.path).getOrThrow()))
                }
            }
        }
        println("VERIFIED $i ${headers.size}")
        for ((mode, query) in listOf("markers" to markers, "mixed" to mixed)) {
            var expected: DexArchiveResult? = null
            repeat(12) { round ->
                repeat(2) { slot ->
                    val fast = (round + slot) % 2 != 0
                    val before = Libdeflate.decodedEntries
                    val start = TimeSource.Monotonic.markNow()
                    val result = Apk.open(path, if (fast) options else fallback).use {
                        it.scanDex(query).getOrThrow()
                    }
                    val elapsed = start.elapsedNow().inWholeNanoseconds
                    val count = Libdeflate.decodedEntries - before
                    check(if (fast) count > 0 else count == 0L)
                    check(!result.visited.stopped && result.files.map { it.file } == headers)
                    if (expected == null) expected = result
                    check(expected == result)
                    println("NATIVE $i $mode ${round - 3} $fast $elapsed $count")
                }
            }
        }
    }
}
