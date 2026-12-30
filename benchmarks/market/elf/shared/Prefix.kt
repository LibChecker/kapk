package io.github.libchecker.kapk

import com.absinthe.libchecker.utils.elf.Reference
import io.github.libchecker.kapk.elf.ElfPrefixInput
import io.github.libchecker.kapk.elf.ElfReader
import io.github.libchecker.kapk.zip.patch
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking

private suspend fun ApkArchive.scan(entry: ApkEntry, mode: String): Layout? {
    if (mode == "stream") return inspectLayout(entry, false) as? Layout
    if (mode == "evidence") return elfLayoutEvidence(entry).valueOrNull()?.let {
        Layout(it.type, it.minDeclaredLoadAlignment, it.storedDataOffset?.takeLowestOneBit())
    }
    // Reproduce the previous coroutine/channel path with the same strict parser.
    val result = if (mode == "channel" && entry.isDeflated) parse {
        withEntryReader(entry) {
            ElfReader(ElfPrefixInput(it::read, entry.size, options.maxBufferBytes), entry.size).layout(null)
        }
    } else elfLayout(entry)
    return result.getOrNull()?.let { Layout(it.type, it.minLoadAlignment, it.zipAlignment) }
}

internal fun prefixComparison(file: File, allocated: () -> Long, cpu: () -> Long) = runBlocking {
    val options = ApkOptions(inputBytes = 64L shl 30, outputBytes = 16L shl 30)
    suspend fun measure(apkFile: File, key: String) {
        val modes = listOf("stream", "channel", "strict", "evidence")
        val expected = mutableMapOf<String, List<Layout?>>()
        for (reuse in listOf(false, true)) {
            val meter = ReadMeter()
            val shared = if (reuse) meter.open(apkFile, options) else null
            shared.use {
                val selected = shared?.nativeLibraryEntries(NativeLibraryScope.ALL)?.getOrThrow()
                for (round in -5 until 12) repeat(4) { slot ->
                    val mode = modes[(round + 8 + slot) % 4]
                    val reads = meter.bytes
                    val scans = meter.midpointReads
                    val output = shared?.session?.budget?.outputLeft ?: options.outputBytes
                    val before = allocated()
                    val startCpu = cpu()
                    val start = System.nanoTime()
                    val apk = shared ?: meter.open(apkFile, options)
                    val entries = selected ?: apk.nativeLibraryEntries(NativeLibraryScope.ALL).getOrThrow()
                    val results = try { entries.map { apk.scan(it, mode) } } finally { if (!reuse) apk.close() }
                    val ns = System.nanoTime() - start
                    val elapsed = cpu() - startCpu
                    val allocation = allocated() - before
                    if (round >= 0) println("PREFIX $key $reuse $mode $round $ns $elapsed $allocation " +
                        "${meter.bytes - reads} ${output - apk.session.budget.outputLeft} ${meter.midpointReads - scans}")
                    check(results == expected.getOrPut(mode) { results })
                }
            }
            val stream = expected.getValue("stream")
            val evidence = expected.getValue("evidence")
            val differences = stream.indices.filter { stream[it] != evidence[it] }
            // The final synthetic case has an invalid header but intact offsets. Never follow those.
            val allowed = if (key == "synthetic") stream.indices.filter { it % 6 == 5 } else emptyList()
            check(differences == allowed) { "Stream mismatch for $key: ${differences.take(6)}" }
            for (i in differences) check(stream[i]?.copy(alignment = null) == evidence[i])
            check(expected["channel"] == expected["strict"])
        }
        println("MATCH $key " + expected.mapValues { it.value.count { v -> v != null } })
    }
    measure(file, file.nameWithoutExtension)
    Apk.open(file, options).use { apk ->
        val zip = lazy { ZipFile(file) }
        try {
            val entries = apk.nativeLibraryEntries(NativeLibraryScope.ALL).getOrThrow()
            var success = 0
            for (entry in entries) {
                val ref = apk.inspectEntry(entry, zip, false)
                val candidate = apk.inspectEntry(entry, zip, true, recover = true)
                if (ref is Detail || candidate is Detail) {
                    check(ref == candidate) { "Detail mismatch ${entry.name}" }
                    success++
                } else check(ref == "IO" && candidate == "MALFORMED")
            }
            println("DETAIL ${file.name} $success/${entries.size} deflated=${entries.count { it.isDeflated }}")
        } finally {
            if (zip.isInitialized()) zip.value.close()
        }
    }
    if (file.name.startsWith("QQ-")) {
        val raw = elf64Fixture()
        val moved = raw.copyOf(60000).patch(32, 4083, 8)
        raw.copyInto(moved, 4083, 64, 64 + raw[56] * 56)
        val missing = raw.patch(0x4b0, 9, 8)
        val names = Elf.withDetails(missing) { it.recoverNeeded() }
        check(names.isPartial && names.valueOrNull()!!.map { it.decodeToString() } ==
            Reference.open(missing).use { it.parseNeededDependencies() })
        val samples = listOf(elf32Fixture(), raw, moved, missing, raw.copyOf(190), raw.patch(20, 9).patch(52, 0, 2))
        val temp = File.createTempFile("prefix", ".apk")
        try {
            ZipOutputStream(temp.outputStream()).use { out ->
                repeat(120) {
                    out.putNextEntry(ZipEntry("lib/test/$it.so"))
                    out.write(samples[it % samples.size])
                    out.closeEntry()
                }
            }
            measure(temp, "synthetic")
        } finally { check(temp.delete()) }
    }
}
