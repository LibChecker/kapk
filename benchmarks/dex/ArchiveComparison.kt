package io.github.libchecker.kapk

import io.github.libchecker.kapk.binary.binaryInput
import io.github.libchecker.kapk.binary.dexInput
import java.io.File
import java.security.MessageDigest
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The compared files differ only in ZIP method or logical DEX count. */
private fun variant(directory: File, inputs: List<ByteArray>, stored: Boolean): File {
    val label = "${inputs.size}-" + if (stored) "stored" else "deflated"
    val file = File(directory, "kapk-$label.apk")
    ZipOutputStream(file.outputStream().buffered()).use { zip ->
        for ((index, bytes) in inputs.withIndex()) {
            val name = if (index == 0) "classes.dex" else "classes${index + 1}.dex"
            val entry = ZipEntry(name)
            entry.time = 946684800000L
            if (stored) {
                entry.method = ZipEntry.STORED
                entry.size = bytes.size.toLong()
                entry.crc = CRC32().apply { update(bytes) }.value
            }
            zip.putNextEntry(entry)
            zip.write(bytes)
        }
    }
    val sha = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).toHexString()
    reportDex("variant-$label sha256=$sha bytes=${file.length()}")
    return file
}

private data class Evidence(
    val classes: MutableMap<String, Pair<String, DexClassHit>> = mutableMapOf(),
    val versions: MutableList<Pair<String, DexAnnotation>> = mutableListOf(),
    val strings: MutableList<Pair<String, String>> = mutableListOf(),
)

private class Batch(val file: File, query: DexScanQuery) {
    private val combined = listOf(query)
    private val parts = query.groups.map { DexScanQuery(groups = mapOf(it.toPair())) } +
        DexScanQuery(annotations = query.annotations) + DexScanQuery(stringPrefixes = query.stringPrefixes)

    suspend fun read(archive: ApkArchive, separate: Boolean, label: String? = null): Evidence {
        val result = Evidence()
        val budget = archive.session.budget
        val input = if (label?.endsWith("-open") == true) archive.options.inputBytes else budget.inputLeft
        val output = budget.outputLeft
        var entries = 0
        var classes = 0
        var methods = 0
        var instructions = 0
        for (request in if (separate) parts else combined) {
            val response = archive.scanDex(request, limits = measurementLimits).getOrThrow()
            entries += response.visited.entries
            for ((dex, matches) in response.files) {
                val source = "${dex.path}@${dex.header.headerOffset}"
                for ((name, hit) in matches.matches) result.classes[name] = source to hit
                for (annotation in matches.annotations) result.versions += source to annotation
                for (value in matches.strings) result.strings += source to value
                classes += matches.traversal.classes
                methods += matches.traversal.methods
                instructions += matches.traversal.instructions
            }
        }
        if (label != null) {
            val kind = if (separate) "separate" else "combined"
            reportDex("$label $kind entries=$entries classes=$classes methods=$methods instructions=$instructions " +
                "input=${input - budget.inputLeft} inflated=${output - budget.outputLeft} " +
                "hits=${result.classes.size} annotations=${result.versions.size} markers=${result.strings.size}")
        }
        return result
    }

    suspend fun open(separate: Boolean): Long = Apk.open(file.path).use {
        read(it, separate).hashCode().toLong()
    }

    suspend fun measure(label: String) {
        val expected = Apk.open(file.path).use { read(it, true, "$label-open") }
        assertEquals(setOf("early", "late", "method"), expected.classes.keys)
        assertTrue(expected.versions.isNotEmpty() && expected.strings.isNotEmpty())
        assertEquals(expected, Apk.open(file.path).use { read(it, false, "$label-open") })
        DexMeasurements("$label-open", 21, 5).compare("separate", "combined", { open(true) }, { open(false) })
        Apk.open(file.path).use { archived ->
            assertEquals(expected, read(archived, true))
            assertEquals(expected, read(archived, true, "$label-reuse"))
            assertEquals(expected, read(archived, false, "$label-reuse"))
            DexMeasurements("$label-reuse", 21, 5).compare(
                "separate", "combined",
                { read(archived, true).hashCode().toLong() }, { read(archived, false).hashCode().toLong() },
            )
        }
    }
}

class ArchiveComparison {
    @Test fun oneStored() = runBlocking { benchmark(true, false) }
    @Test fun oneDeflated() = runBlocking { benchmark(false, false) }
    @Test fun twoStored() = runBlocking { benchmark(true, true) }
    @Test fun twoDeflated() = runBlocking { benchmark(false, true) }

    private suspend fun benchmark(stored: Boolean, multiple: Boolean) {
        val source = fixedInput()
        try {
            val primary = source.dexBytes("classes7.dex")
            val query = targets(primary).batch()
            val inputs = if (multiple) listOf(source.dexBytes("classes9.dex"), primary) else listOf(primary)
            val file = variant(source.parentFile!!, inputs, stored)
            try {
                Batch(file, query).measure(file.nameWithoutExtension)
            } finally {
                file.delete()
            }
        } finally {
            source.delete()
        }
    }

    @Test
    fun verifyFullArchiveAndStreamedClasses() = runBlocking<Unit> {
        val source = fixedInput()
        try {
            val query = targets(source.dexBytes("classes7.dex")).batch()
            val batch = Batch(source, query)
            val expected = Apk.open(source.path).use { batch.read(it, true, "all-open") }
            assertEquals(expected, Apk.open(source.path).use { batch.read(it, false, "all-open") })
            DexMeasurements("all-open", 21, 5).compare(
                "separate", "combined", { batch.open(true) }, { batch.open(false) },
            )
            val full = mutableMapOf<Pair<DexFile, Int>, String>()
            val files = Apk.open(source.path).use { it.dexFiles().getOrThrow() }
            Apk.open(source.path).use { archive ->
                for (dex in files) {
                    val classes = archive.dexIndex(dex.path, headerOffset = dex.header.headerOffset).getOrThrow().classes!!
                    for ((index, name) in classes.withIndex()) full[dex to index] = name
                }
            }
            Apk.open(source.path, ApkOptions(maxBufferBytes = 0)).use { archive ->
                val result = archive.visitDexClasses { dex, index, name ->
                    assertEquals(full.remove(dex to index), name)
                    DexFileVisit.CONTINUE
                }.getOrThrow()
                assertTrue(full.isEmpty())
                reportDex("stream entries=${result.entries} descriptors=${result.classes} bufferLimit=0")
            }
            suspend fun enumerate(stream: Boolean, report: Boolean = false): Long {
                val options = if (stream) ApkOptions(maxBufferBytes = 0) else ApkOptions()
                return Apk.open(source.path, options).use { apk ->
                    var checksum = 0L
                    fun accept(dex: DexFile, ordinal: Int, name: String) {
                        checksum += (dex.path.hashCode().toLong() * 31 + ordinal) * 31 + name.hashCode()
                    }
                    if (stream) {
                        apk.visitDexClasses { dex, ordinal, name ->
                            accept(dex, ordinal, name)
                            DexFileVisit.CONTINUE
                        }.getOrThrow()
                    } else {
                        for (dex in files) {
                            val result = apk.dexIndex(dex.path, headerOffset = dex.header.headerOffset).getOrThrow()
                            result.classes!!.forEachIndexed { i, name -> accept(dex, i, name) }
                        }
                    }
                    if (report) reportDex("enumerate stream=$stream input=${options.inputBytes - apk.session.budget.inputLeft} " +
                        "inflated=${options.outputBytes - apk.session.budget.outputLeft}")
                    checksum
                }
            }
            assertEquals(enumerate(false, true), enumerate(true, true))
            DexMeasurements("enumerate", 21, 5).compare(
                "full", "stream", { enumerate(false) }, { enumerate(true) },
            )
        } finally {
            source.delete()
        }
    }
}

class PageComparison {
    @Test
    fun comparePageAccess() = runBlocking<Unit> {
        val source = fixedInput()
        try {
            val primary = source.dexBytes("classes7.dex")
            val query = targets(primary).batch()
            val file = variant(source.parentFile!!, listOf(primary), true)
            try {
                Apk.open(file.path).use { apk ->
                    val entry = apk.entry("classes.dex").getOrThrow()!!
                    suspend fun run(pinned: Boolean): DexScanResult {
                        val input = if (pinned) apk.dexInput(entry) else apk.binaryInput(entry)
                        return input.dexView(entry.size, 0, measurementLimits, apk).use {
                            it.scan(query).getOrThrow()
                        }
                    }
                    assertEquals(run(false), run(true))
                    DexMeasurements("stored-pages", 21, 5).compare(
                        "paged", "pinned", { run(false).hashCode().toLong() }, { run(true).hashCode().toLong() },
                    )
                }
            } finally {
                file.delete()
            }
        } finally {
            source.delete()
        }
    }
}
