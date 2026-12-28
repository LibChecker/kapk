package io.github.libchecker.kapk

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Differential checks on the same frozen archive used for the instruction measurements. */
class ApiComparison {
    @Test fun archiveReuse() = runBlocking<Unit> {
        val file = fixedInput()
        try {
            val uncached = ApkOptions(maxManifestCacheEntries = 0)
            Apk.open(file, uncached).use { baseline ->
                Apk.open(file).use { cached ->
                    val queries = listOf(ManifestQuery.Full, ManifestQuery.Basic, ManifestQuery.Identity)
                    suspend fun results(archive: ApkArchive) = queries.map { archive.readManifest(it).getOrThrow() }
                    assertEquals(results(baseline), results(cached))
                    for (archive in listOf(baseline, cached)) {
                        val budget = archive.session.budget
                        val input = budget.inputLeft
                        val output = budget.outputLeft
                        results(archive)
                        reportDex("api-cache enabled=${archive === cached} input=${input - budget.inputLeft} " +
                            "inflated=${output - budget.outputLeft}")
                    }
                    suspend fun lookup(archive: ApkArchive): Long {
                        var total = 0L
                        for (query in queries) {
                            val manifest = archive.readManifest(query).getOrThrow()
                            total += manifest.identity.packageName.length + (manifest.components?.size ?: 0)
                        }
                        return total
                    }
                    DexMeasurements("api-cache", 101, 20).compare("off", "on", { lookup(baseline) }, { lookup(cached) })
                }
            }
            Apk.open(file, ApkOptions(selective = true)).use { scan ->
                Apk.open(file).use { indexed ->
                    val names = indexed.entries().getOrThrow().mapNotNull { it.name }.take(8)
                    suspend fun lookup(archive: ApkArchive) = names.map { archive.entry(it).getOrThrow()!!.ordinal }
                    assertEquals(lookup(scan), lookup(indexed))
                    DexMeasurements("api-entries", 61, 10).compare(
                        "selective", "indexed",
                        { lookup(scan).sum().toLong() }, { lookup(indexed).sum().toLong() },
                    )
                }
            }
            Apk.open(file).use { apk ->
                val path = "classes7.dex"
                val expected = apk.readEntry(path).getOrThrow()
                var cursor = 0
                apk.readEntryTo(path) { chunk ->
                    assertTrue(expected.copyOfRange(cursor, cursor + chunk.size).contentEquals(chunk))
                    cursor += chunk.size
                }.getOrThrow()
                assertEquals(expected.size, cursor)
                DexMeasurements("api-entry", 41, 9).compare(
                    "buffer", "stream",
                    { apk.readEntry(path).getOrThrow().size.toLong() },
                    {
                        var total = 0L
                        apk.readEntryTo(path) { total += it.size }.getOrThrow()
                        total
                    },
                )
            }
        } finally {
            file.delete()
        }
    }

    @Test fun batchDsl() = runBlocking<Unit> {
        val file = fixedInput()
        try {
            val bytes = file.dexBytes("classes7.dex")
            val targets = targets(bytes)
            fun built() = dexScanQuery {
                group("early") { string(targets.early) }
                group("late") { string(targets.late) }
                group("method") { calls(targets.method) }
                group("negative") { calls(targets.method.copy(name = "kapkMissingMethod")) }
                annotations("kotlin.Metadata") { elements("mv") }
                stringPrefix("~~D8")
                stringPrefix("~~R8")
            }
            val plan = targets.batch()
            assertEquals(plan, built())
            suspend fun evaluate(query: DexScanQuery) = Dex.openOrThrow(bytes, limits = measurementLimits).use {
                it.scan(query).getOrThrow()
            }
            val result = evaluate(plan)
            assertEquals(result, evaluate(built()))
            reportDex("api-dsl methods=${result.traversal.methods} instructions=${result.traversal.instructions}")
            DexMeasurements("api-dsl", 41, 9).compare(
                "reused", "build",
                { evaluate(plan).matches.size.toLong() }, { evaluate(built()).matches.size.toLong() },
            )
        } finally {
            file.delete()
        }
    }
}
