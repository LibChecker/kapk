package io.github.libchecker.kapk

import io.github.libchecker.kapk.binary.binaryInput
import io.github.libchecker.kapk.elf.ElfReader
import java.io.DataInputStream
import java.io.File
import java.util.zip.ZipFile

internal val entryModes = setOf("paths", "libraries", "layout", "reused", "layoutFull", "layoutOnly", "entryIo")

private suspend fun ApkArchive.layouts(fast: Boolean) =
    nativeLibraryEntries(NativeLibraryScope.ALL).getOrThrow().map { entry ->
        // Parse the same fields in both branches, including for entries with malformed notes.
        val result = if (fast || entry.isStored) elfLayout(entry) else parse {
            ElfReader(binaryInput(entry), entry.size).layout(null)
        }
        check(result.isComplete || result.issues.single().kind == IssueKind.MALFORMED) { result.issues }
        entry.ordinal to result.getOrNull()
    }

/** Alternate the order of a baseline and candidate, and check results outside the timer. */
internal suspend fun measureEntryQueries(file: File, key: String, mode: String, allocated: () -> Long) {
    suspend fun <T> pair(
        name: String, options: ApkOptions, samples: Int = 15,
        reused: ApkArchive? = null,
        query: suspend ApkArchive.(Boolean) -> T,
    ) {
        if (mode == "entryIo") {
            var reference: T? = null
            for (candidate in listOf(false, true)) {
                val meter = ReadMeter()
                meter.open(file, options).use { apk ->
                    if (reused != null) apk.entries().getOrThrow()
                    val bytes = meter.bytes
                    val scans = meter.midpointReads
                    val result = apk.query(candidate)
                    if (candidate) check(result == reference) { "$key $name I/O pass differs" }
                    else reference = result
                    println("ENTRY_IO $key $name $candidate ${meter.bytes - bytes} ${meter.midpointReads - scans}")
                }
            }
            return
        }
        suspend fun call(candidate: Boolean, round: Int): T {
            val input = reused?.session?.budget?.inputLeft ?: options.inputBytes
            val output = reused?.session?.budget?.outputLeft ?: options.outputBytes
            val bytes = allocated()
            val start = System.nanoTime()
            val archive = reused ?: Apk.open(file, options)
            val result = if (reused == null) archive.use { it.query(candidate) } else archive.query(candidate)
            val ns = System.nanoTime() - start
            val allocation = allocated() - bytes
            val budget = archive.session.budget
            println("ENTRY $key $name $round $candidate $ns $allocation " +
                "${input - budget.inputLeft} ${output - budget.outputLeft}")
            return result
        }
        val expected = call(false, -4)
        for (round in -3 until samples) {
            repeat(2) { slot ->
                val observed = call((round + slot) % 2 == 0, round)
                check(expected == observed) { "$key $name round $round differs" }
            }
        }
    }

    val selective = ApkOptions(selective = true)
    val indexed = ApkOptions(outputBytes = 512L * 1024 * 1024)
    if (mode == "reused" || mode == "entryIo") {
        val limits = ApkOptions(inputBytes = 16L shl 30, outputBytes = 16L shl 30)
        Apk.open(file, limits).use { apk ->
            apk.entries().getOrThrow()
            pair("indexedSuffix", limits, samples = 31, reused = apk) { fast ->
                (if (fast) entriesWithSuffix(".so") else findEntries { it.name?.endsWith(".so") == true })
                    .getOrThrow().map { it.ordinal }
            }
            pair("indexedLayout", limits, samples = 11, reused = apk) { fast -> layouts(fast) }
            println("VERIFIED $key $mode")
        }
    }
    if (mode == "layout" || mode == "entryIo") {
        pair("layout", indexed, samples = 11) { fast -> layouts(fast) }
        Apk.open(file, indexed).use { apk ->
            val results = apk.layouts(true)
            val entries = apk.entriesWithSuffix(".so").getOrThrow()
            var complete = 0
            for ((index, entry) in entries.withIndex()) {
                val full = apk.elf(entry)
                if (!full.isComplete) {
                    check(full.issues.single().kind == IssueKind.MALFORMED)
                    continue
                }
                val elf = full.getOrThrow()
                val offset = if (entry.isStored) apk.dataOffset(entry).getOrThrow() else null
                check(ElfLayout(elf.bits, elf.littleEndian, elf.type, elf.machine, elf.loads, offset) == results[index].second)
                complete++
            }
            println("FULL $key $complete")
            println("VERIFIED $key layout ${results.size} ${results.count { it.second != null }} ${results.hashCode()}")
        }
    }
    if (mode == "layoutFull" || mode == "layoutOnly") {
        repeat(3) { Apk.open(file, indexed).use { apk -> apk.layouts(mode == "layoutOnly") } }
        val memory = File("/proc/self/status").readLines().single { it.startsWith("VmHWM:") }
        println("RSS $key $mode ${memory.filter { it.isDigit() }}")
    }
    if (mode == "libraries" || mode == "entryIo") {
        Apk.open(file, selective).use { apk ->
            val records = apk.nativeLibraryEntries(strictNames = true).getOrThrow()
            val offsets = apk.dataOffsets(records).getOrThrow()
            check(apk.nativeLibraries().getOrThrow().map { it.path to it.dataOffset } ==
                records.map { it.name to offsets.getValue(it) })
            println("VERIFIED $key libraries ${records.size}")
        }
        pair("libraries", selective) { fast ->
            (if (fast) nativeLibraryEntries() else findEntries { it.libraryPath() != null })
                .getOrThrow().map { it.ordinal }
        }
        pair("offsets", selective) { fast ->
            val entries = nativeLibraryEntries().getOrThrow()
            val offsets = if (fast) dataOffsets(entries).getOrThrow()
                else entries.associateWith { dataOffset(it).getOrThrow() }
            offsets.map { it.key.ordinal to it.value }
        }
    }
    if (mode == "paths" || mode == "entryIo") {
        ZipFile(file).use { zip ->
            Apk.open(file, selective).use { apk ->
                val all = apk.entriesWithSuffix(".so").getOrThrow()
                check(all.map { it.name } == zip.entries().asSequence().map { it.name }.filter { it.endsWith(".so") }.toList())
                for (entry in all) {
                    val expected = ByteArray(12)
                    DataInputStream(zip.getInputStream(zip.getEntry(entry.name))).use { it.readFully(expected) }
                    check(apk.readEntryPrefix(entry, 12).getOrThrow().contentEquals(expected))
                }
                println("VERIFIED $key paths ${all.size}")
            }
        }
        pair("assets", selective) { fast ->
            (if (fast) entriesWithPrefix("assets/") else findEntries { it.name?.startsWith("assets/") == true })
                .getOrThrow().map { it.ordinal }
        }
        pair("suffix", selective) { fast ->
            (if (fast) entriesWithSuffix(".so") else findEntries { it.name?.endsWith(".so") == true })
                .getOrThrow().map { it.ordinal }
        }
        pair("combined", selective) { fast ->
            (if (fast) entriesWithSuffix(".so", "lib/") else findEntries {
                it.name?.let { path -> path.startsWith("lib/") && path.endsWith(".so") } == true
            }).getOrThrow().map { it.ordinal }
        }
        pair("prefix12", indexed) { fast ->
            findEntries { it.name?.endsWith(".so") == true }.getOrThrow().map { entry ->
                val bytes = if (fast) readEntryPrefix(entry, 12).getOrThrow() else ByteArray(12).also {
                    DataInputStream(openInputStream(entry)).use { input -> input.readFully(it) }
                }
                bytes.contentHashCode()
            }
        }
    }
}
