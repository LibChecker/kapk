package io.github.libchecker.kapk.libdeflate

import io.github.libchecker.kapk.*
import java.io.File
import java.util.zip.ZipFile
import kotlin.test.Test
import kotlinx.coroutines.runBlocking

/** Exercise the JVM runtime JAR on the same APKs used on-device. */
class DecoderBenchmark {
    @Test fun measure() = runBlocking {
        val dir = File(System.getProperty("kapk.marketInputs"))
        val files = dir.listFiles()!!.filter { it.extension == "apk" }.sortedBy { it.name }
        check(files.size == 4)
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
        val options = ApkOptions(outputBytes = 512L * 1024 * 1024)
        for ((index, file) in files.withIndex()) {
            val headers = Apk.open(file, options).use { it.dexFiles().getOrThrow() }
            val fallback = options.copy(maxBufferBytes = headers.maxOf { it.header.fileSize }.toInt())
            Apk.open(file, options).use { apk ->
                ZipFile(file).use { zip ->
                    for (header in headers) {
                        val data = apk.readEntry(header.path).getOrThrow()
                        zip.getInputStream(zip.getEntry(header.path)).use { check(data.contentEquals(it.readBytes())) }
                    }
                }
            }
            println("VERIFIED $index ${headers.size}")
            for ((name, query) in listOf("markers" to markers, "mixed" to mixed)) {
                var expected: DexArchiveResult? = null
                repeat(12) { round ->
                    repeat(2) { slot ->
                        val fast = (round + slot) % 2 != 0
                        val before = Libdeflate.decodedEntries
                        val t = System.nanoTime()
                        val result = Apk.open(file, if (fast) options else fallback).use {
                            it.scanDex(query).getOrThrow()
                        }
                        val elapsed = System.nanoTime() - t
                        val count = Libdeflate.decodedEntries - before
                        check(if (fast) count > 0 else count == 0L)
                        check(!result.visited.stopped && result.files.map { it.file } == headers)
                        if (expected == null) expected = result
                        check(expected == result)
                        println("JVM $index $name ${round - 3} $fast $elapsed $count")
                    }
                }
            }
        }
    }
}
