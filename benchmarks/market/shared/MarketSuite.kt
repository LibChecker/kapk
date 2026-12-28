package io.github.libchecker.kapk

import java.io.DataInputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.zip.ZipFile
import kotlinx.coroutines.runBlocking

private fun File.sha256(): String {
    val hash = MessageDigest.getInstance("SHA-256")
    inputStream().buffered().use { input ->
        val bytes = ByteArray(256 * 1024)
        while (true) {
            val count = input.read(bytes)
            if (count < 0) break
            hash.update(bytes, 0, count)
        }
    }
    return hash.digest().toHexString()
}

private suspend fun ApkArchive.indexedOverview() = ApkOverview(
    readManifest().getOrThrow(), entries().getOrThrow().size, dexFiles().getOrThrow(),
    nativeLibraries().getOrThrow(), signingInfo().getOrThrow(), resources.locales().getOrThrow(),
    applicationLabel().getOrThrow(),
)

private val markerQuery = dexScanQuery {
    group("initializer") { className("androidx.startup.InitializationProvider") }
    poolString("Lkotlin/Metadata;")
    stringPrefix("~~R8{")
    stringPrefix("~~D8{")
}

private class MarketInput(val file: File, val key: String) {
    val cases = mutableListOf<MarketCase>()

    /** The timed path uses the normal file adapter. Counters come from an equivalent untimed pass. */
    suspend fun <T : Any> fresh(
        name: String,
        options: ApkOptions = ApkOptions(),
        query: suspend ApkArchive.() -> T,
    ): T {
        val meter = ReadMeter()
        val expected = meter.open(file, options).use { apk ->
            val result = apk.query()
            val budget = apk.session.budget
            println("MARKET io $key $name read=${meter.bytes} charged=${options.inputBytes - budget.inputLeft} " +
                "inflated=${options.outputBytes - budget.outputLeft} mid=${meter.midpointReads} " +
                "worker=${if (meter.workerReads) 1 else 0}")
            result
        }
        val case = MarketCase(name, expected) { Apk.open(file, options).use { it.query() } }
        check(case.read() == expected)
        cases += case
        return expected
    }

    suspend fun reused(archive: ApkArchive, enabled: Boolean, expected: ApkManifest) {
        val name = if (enabled) "hit" else "uncached"
        val options = ApkOptions(maxManifestCacheEntries = if (enabled) 2 else 0)
        val meter = ReadMeter()
        meter.open(file, options).use { apk ->
            check(apk.readManifest().getOrThrow() == expected)
            val before = meter.bytes
            val middle = meter.midpointReads
            val input = apk.session.budget.inputLeft
            val output = apk.session.budget.outputLeft
            check(apk.readManifest().getOrThrow() == expected)
            println("MARKET io $key $name read=${meter.bytes - before} " +
                "charged=${input - apk.session.budget.inputLeft} inflated=${output - apk.session.budget.outputLeft} " +
                "mid=${meter.midpointReads - middle} worker=0")
        }
        check(archive.readManifest().getOrThrow() == expected)
        cases += MarketCase(name, expected) { archive.readManifest().getOrThrow() }
    }
}

private suspend fun File.verify(summary: ApkOverview, full: ApkManifest) {
    ZipFile(this).use { zip ->
        check(zip.size() == summary.entryCount)
        val manifest = zip.getInputStream(zip.getEntry("AndroidManifest.xml")).use { it.readBytes() }
        check(ApkManifest.read(manifest, ManifestQuery.Full).getOrThrow() == full)
        val names = zip.entries().asSequence().map { it.name }.toList()
        check(names.filter { dexPath.matches(it) } == summary.dexFiles.map { it.path }.distinct())
        for (dex in summary.dexFiles) {
            val data = ByteArray(100)
            DataInputStream(zip.getInputStream(zip.getEntry(dex.path))).use { stream ->
                var offset = dex.header.headerOffset
                while (offset > 0) offset -= stream.skip(offset).also { check(it > 0) }
                stream.readFully(data)
            }
            check(ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).getInt(96) == dex.header.classes)
        }
        val library = Regex("lib/[^/]+/[^/]+[.]so")
        check(names.filter { library.matches(it) } == summary.nativeLibraries.map { it.path })
    }
}

internal fun runMarket(
    mode: String,
    files: List<File>,
    parallel: (suspend ApkArchive.(DexScanQuery) -> DexArchiveResult)? = null,
    allocated: () -> Long,
) = runBlocking {
    require(mode in setOf("probe", "archive", "dex") && files.isNotEmpty())
    println("MARKET env mode=$mode vm=${System.getProperty("java.vm.name")} version=${System.getProperty("java.version")} " +
        "heap=${Runtime.getRuntime().maxMemory()}")
    for (file in files) {
        require(file.isFile)
        val hash = file.sha256()
        val key = hash.take(12)
        println("MARKET input $key bytes=${file.length()} sha256=$hash")
        val input = MarketInput(file, key)
        if (mode != "dex") {
            val selective = ApkOptions(selective = true)
            val identity = input.fresh("identity", selective) { readManifest(ManifestQuery.Identity).getOrThrow().identity }
            check(identity == Apk.identity(file).getOrThrow())
            val basic = input.fresh("basic", selective) { readManifest().getOrThrow() }
            val full = input.fresh("full", selective) { readManifest(ManifestQuery.Full).getOrThrow() }
            val indexed = input.fresh("indexed") { indexedOverview() }
            val overview = input.fresh("overview") { overview().getOrThrow() }
            check(indexed == overview && overview == Apk.overview(file).getOrThrow())
            check(identity == basic.identity && identity == full.identity && basic == overview.manifest)
            file.verify(overview, full)
            println("MARKET data $key package=${identity.packageName} version=${identity.versionName?.text} " +
                "code=${identity.versionCode} entries=${overview.entryCount} dex=${overview.dexFiles.size} " +
                "classes=${overview.dexFiles.sumOf { it.header.classes }} so=${overview.nativeLibraries.size} " +
                "components=${full.components?.size} locales=${overview.locales.size}")
            Apk.open(file, ApkOptions(maxManifestCacheEntries = 0)).use { uncached ->
                Apk.open(file).use { cached ->
                    input.reused(uncached, false, basic)
                    input.reused(cached, true, basic)
                    if (mode == "archive") measure(key, input.cases, 7, 31, allocated)
                }
            }
        }
        if (mode != "archive") {
            input.cases.clear()
            val headers = Apk.open(file).use { it.dexFiles().getOrThrow() }
            val options = ApkOptions(outputBytes = 512L * 1024 * 1024)
            val scan = input.fresh("markers", options) {
                scanDex(markerQuery).getOrThrow()
            }
            check(scan.files.map { it.file } == headers && !scan.visited.stopped)
            if (parallel != null) {
                val concurrent = input.fresh("parallel", options) { parallel(markerQuery) }
                check(scan == concurrent) { "Parallel scan differs from serial scan" }
            }
            println("MARKET scan $key dex=${scan.visited.logicalFiles} groups=${scan.matchedGroups.size} " +
                "strings=${scan.files.sumOf { it.result.strings.size }} classes=${scan.files.sumOf { it.result.traversal.classes }}")
            if (mode == "dex") measure(key, input.cases, 3, 21, allocated)
        }
        println("MARKET done $key")
    }
}
