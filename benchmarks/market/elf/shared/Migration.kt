package io.github.libchecker.kapk

import com.absinthe.libchecker.utils.elf.ElfParser
import com.absinthe.libchecker.utils.elf.Reference
import java.io.File
import java.util.zip.ZipFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking

private const val MIB = 1024 * 1024
internal data class Layout(val type: Int, val alignment: Long?, val zip: Long?)
internal data class Detail(val deps: List<String>, val exports: List<String>, val stripped: Boolean)

private inline fun <T> attempt(block: () -> T): Any = try {
    requireNotNull(block())
} catch (e: CancellationException) {
    throw e
} catch (e: ApkException) {
    e.issue.kind.name
} catch (e: java.io.IOException) {
    "IO"
}

internal suspend fun ElfDetails.detail(recover: Boolean = false): ParseResult<Detail> {
    val exports = mutableListOf<String>()
    var first = true
    val visitor = object : ElfSymbolVisitor {
        override fun namePrefixes() = listOf("Java_", "JNI_")
        override fun table(table: ElfSymbolTable): ElfTableAction {
            if (!first) return ElfTableAction.SKIP
            first = false
            return ElfTableAction.VISIT
        }
        override fun symbol(symbol: ElfSymbol): Boolean {
            if (symbol.defined && symbol.type == 2 && symbol.binding == 1) exports += symbol.name
            return true
        }
    }
    return (if (recover) recoverNeeded() else needed()).flatMap { raw ->
        val deps = raw.map { it.toString(Charsets.ISO_8859_1) }
        (if (recover) recoverSymbols(visitor = visitor) else visitSymbols(visitor = visitor)).map {
            Detail(deps, exports, it.hasStaticTable == false)
        }
    }
}

internal suspend fun ApkArchive.inspectEntry(
    entry: ApkEntry, zip: Lazy<ZipFile>, candidate: Boolean, recover: Boolean = false,
): Any = attempt {
    fun ParseResult<Detail>.accept() = let { result ->
        if (result.isPartial) println("PARTIAL ${entry.name} ${result.issues}")
        if (recover) result.valueOrNull() ?: result.getOrThrow() else result.getOrThrow()
    }
    if (!candidate) {
        val bytes = if (entry.size <= MIB) readEntry(entry).getOrThrow() else null
        val deps = bytes?.let { Elf.read(it).getOrNull()?.needed }?.takeIf { it.all { s -> s.all { c -> c.code < 128 } } }
        val parser = if (bytes != null) Reference.open(bytes)
        else ElfParser(zip.value.getInputStream(zip.value.getEntry(entry.name)))
        parser.use { Detail(deps ?: it.parseNeededDependencies(), it.parseEntryPoints(), it.isSymbolTableStripped) }
    } else if (entry.isStored || entry.size <= MIB) {
        withElfDetails(entry) { it.detail(recover) }.accept()
    } else {
        val directory = File(System.getProperty("java.io.tmpdir"), "kapk-${java.util.UUID.randomUUID()}")
        check(directory.mkdir())
        val temp = File(directory, "library")
        try {
            stageElf(entry, temp).getOrThrow()
            Elf.withDetails(temp) { it.detail(recover) }.accept()
        } finally {
            if (temp.exists()) check(temp.delete())
            check(directory.delete())
        }
    }
}

internal suspend fun ApkArchive.inspectLayout(entry: ApkEntry, candidate: Boolean): Any = attempt {
    if (!candidate && entry.isDeflated) {
        ElfParser(openInputStream(entry)).use {
            it.parseHeader()
            Layout(it.eType, it.minPageSize.toLong().takeIf { n -> n >= 0 }, null)
        }
    } else {
        val value = elfLayout(entry).getOrThrow()
        Layout(value.type, value.minLoadAlignment, value.zipAlignment)
    }
}

internal fun migration(file: File, paths: File, allocated: () -> Long, cpu: () -> Long) = runBlocking {
    val key = file.nameWithoutExtension
    val options = ApkOptions(inputBytes = 16L shl 30, outputBytes = 16L shl 30)
    val names = File(paths, file.name + ".txt").readLines().toSet() + "AndroidManifest.xml"
    val xml = Apk.open(file, options).use { archive ->
        archive.entries().getOrThrow().filter {
            it.name in names
        }.map { requireNotNull(it.name) to archive.readEntry(it).getOrThrow() }
    }
    check(names == xml.map { it.first }.toSet())
    val counts = xml.map { (path, bytes) ->
        val checked = BinaryXml.visitChecked(bytes) {}
        val plain = BinaryXml.format(bytes)
        val marked = BinaryXml.formatWithTokens(bytes)
        check(plain == marked.map { it.text })
        if (plain.issues.isNotEmpty()) println("XML_ISSUE $key $path ${plain.issues.first()}")
        fun status(v: ParseResult<*>) = if (v.isComplete) "ok" else if (v.isPartial) "partial" else "failed"
        status(checked) + "/" + status(plain)
    }
    println("XML_COUNT $key ${counts.groupingBy { it }.eachCount()}")
    for (round in -3 until 11) for (slot in 0..2) {
        val mode = if (round % 2 == 0) slot else 2 - slot
        val before = allocated()
        val cpuStart = cpu()
        val start = System.nanoTime()
        for ((_, bytes) in xml) when (mode) {
            0 -> BinaryXml.visitChecked(bytes) {}
            1 -> BinaryXml.format(bytes)
            else -> BinaryXml.formatWithTokens(bytes)
        }
        val ns = System.nanoTime() - start
        println("XML_TIME $key $mode $round $ns ${cpu() - cpuStart} ${allocated() - before}")
    }
    for (mode in listOf("stream", "detail")) {
        var expected: List<Any>? = null
        var alternate: List<Any>? = null
        for (round in -4 until 11) for (slot in 0..1) {
            val candidate = (round + slot) % 2 == 0
            val meter = ReadMeter()
            val zip = lazy { ZipFile(file) }
            val before = allocated()
            val cpuStart = cpu()
            val start = System.nanoTime()
            val apk = if (round == -4) meter.open(file, options) else Apk.open(file, options)
            val entries: List<ApkEntry>
            val results = try {
                apk.use {
                    entries = apk.nativeLibraryEntries(NativeLibraryScope.ALL).getOrThrow()
                    entries.map { entry ->
                        if (mode == "stream") apk.inspectLayout(entry, candidate)
                        else apk.inspectEntry(entry, zip, candidate)
                    }
                }
            } finally {
                if (zip.isInitialized()) zip.value.close()
            }
            val ns = System.nanoTime() - start
            val elapsed = cpu() - cpuStart
            val allocation = allocated() - before
            println("ELF_TIME $key $mode $candidate $round $ns $elapsed $allocation ${meter.bytes} " +
                "${options.outputBytes - apk.session.budget.outputLeft}")
            if (round == -4) {
                if (candidate) alternate = results else expected = results
                if (slot == 1) {
                    val diff = results.indices.filter { expected!![it] != alternate!![it] }
                    val staged = entries.filter { it.isDeflated && it.size > MIB }
                    println("ELF_COUNT $key $mode ${entries.size} ${diff.size} ${staged.size} ${staged.sumOf { it.size }}")
                    for (i in diff) {
                        val a = expected!![i]
                        val b = alternate!![i]
                        val reason = if (a is Detail && b is Detail)
                            "deps=${a.deps == b.deps} jni=${a.exports == b.exports} stripped=${a.stripped == b.stripped}"
                        else "${if (a is Detail) "ok" else a} / ${if (b is Detail) "ok" else b}"
                        println("DIFF $key $mode ${entries[i].name} $reason")
                    }
                }
            } else check(results == if (candidate) alternate else expected)
        }
    }
    println("MIGRATION_DONE $key")
}

// One worker per build. The driver alternates workers without discarding JIT state.
internal fun runDetail(file: File, profile: Boolean, allocated: () -> Long, cpu: () -> Long) = runBlocking {
    val options = ApkOptions(inputBytes = 16L shl 30, outputBytes = 16L shl 30)
    if (profile) {
        repeat(3) { round ->
            Apk.open(file, options).use { apk ->
                val entries = apk.nativeLibraryEntries(NativeLibraryScope.ALL).getOrThrow()
                val large = entries.filter { it.isDeflated && it.size > MIB }
                val timings = mutableMapOf<String, LongArray>()
                suspend fun <T> measure(name: String, block: suspend () -> T): T {
                    val row = timings.getOrPut(name) { LongArray(3) }
                    val bytes = allocated()
                    val start = System.nanoTime()
                    val t = cpu()
                    try { return block() } finally {
                        row[1] += cpu() - t
                        row[0] += System.nanoTime() - start
                        row[2] += allocated() - bytes
                    }
                }
                val dir = File(System.getProperty("java.io.tmpdir"), "profile-${java.util.UUID.randomUUID()}")
                check(dir.mkdir())
                val temp = File(dir, "file")
                try {
                    for (entry in large) {
                        measure("stage") { apk.stageElf(entry, temp).getOrThrow() }
                        measure("parse") { attempt { Elf.withDetails(temp) { it.detail() }.getOrThrow() } }
                        measure("needed") { Elf.needed(temp) }
                        check(temp.delete())
                    }
                    measure("inflate") { for (entry in large) apk.readEntryTo(entry) {}.getOrThrow() }
                    measure("blocks") {
                        val buffer = ByteArray(65536)
                        for (entry in large) {
                            val inflater = checkNotNull(apk.session.root.blockInflater())
                            apk.zip.readBlocks(entry, inflater, buffer) { true }
                        }
                    }
                    val zip = lazy { ZipFile(file) }
                    val rest = entries - large.toSet()
                    measure("small") { for (entry in rest) apk.inspectEntry(entry, zip, true) }
                    try {
                        measure("reference") { for (entry in large) apk.inspectEntry(entry, zip, false) }
                    } finally {
                        if (zip.isInitialized()) zip.value.close()
                    }
                    for ((name, row) in timings) println("PROFILE ${file.name} $round $name ${row.joinToString(" ")}")
                } finally {
                    temp.delete()
                    dir.delete()
                }
            }
        }
        return@runBlocking
    }
    var expected: List<Any>? = null
    println("READY")
    while (true) {
        val round = readlnOrNull()?.toInt() ?: break
        val zip = lazy { ZipFile(file) }
        val before = allocated()
        val t = cpu()
        val start = System.nanoTime()
        val apk = Apk.open(file, options)
        val entries: List<ApkEntry>
        val results = apk.use {
            entries = apk.nativeLibraryEntries(NativeLibraryScope.ALL).getOrThrow()
            entries.map { apk.inspectEntry(it, zip, true) }
        }
        val ns = System.nanoTime() - start
        val elapsed = cpu() - t
        val allocation = allocated() - before
        if (expected == null) {
            expected = results
            val bytes = java.io.ByteArrayOutputStream()
            java.io.DataOutputStream(bytes).use { out ->
                for ((i, result) in results.withIndex()) {
                    out.writeInt(entries[i].ordinal)
                    out.writeUTF(entries[i].name!!)
                    if (result is Detail) {
                        out.writeBoolean(true)
                        for (names in listOf(result.deps, result.exports)) {
                            out.writeInt(names.size)
                            names.forEach { out.writeUTF(it) }
                        }
                        out.writeBoolean(result.stripped)
                    } else {
                        out.writeBoolean(false)
                        out.writeUTF(result as String)
                    }
                }
            }
            println("RESULT ${entries.size} ${java.security.MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray()).toHexString()}")
        } else check(results == expected)
        val rss = File("/proc/self/status").takeIf { it.isFile }?.readLines()?.first { it.startsWith("VmHWM:") }
            ?.filter { it.isDigit() } ?: "0"
        println("TIME $round $ns $elapsed $allocation ${options.inputBytes - apk.session.budget.inputLeft} " +
            "${options.outputBytes - apk.session.budget.outputLeft} $rss")
    }
}
