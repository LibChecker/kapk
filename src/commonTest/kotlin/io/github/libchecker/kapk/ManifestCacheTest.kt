package io.github.libchecker.kapk

import io.github.libchecker.kapk.ManifestField.*
import io.github.libchecker.kapk.binary.fixtureEntry
import io.github.libchecker.kapk.zip.Member
import io.github.libchecker.kapk.zip.ZipFixture
import io.github.libchecker.kapk.zip.patch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlin.test.*

class ManifestCacheTest {
    @Test fun fieldSetsAndNamedFlagsHavePredictableDefaults() = runTest {
        assertEquals(ManifestQuery.Basic, ManifestQuery())
        assertEquals(ManifestQuery.Identity, ManifestQuery.of())
        assertEquals(ManifestQuery.of(COMPONENTS), ManifestQuery(components = true))
        assertEquals(ManifestQuery.of(COMPONENTS, INTENT_FILTERS), ManifestQuery(intentFilters = true))
        assertEquals(ManifestQuery.of(SDK, SDK), ManifestQuery.of(SDK))
        assertEquals(ManifestQuery.Basic, ManifestQuery.Basic + INTENT_FILTERS - COMPONENTS)
        assertEquals(ManifestQuery.Full, ManifestQuery.of(*ManifestField.entries.toTypedArray()))
        Apk.open(baseApk()).use {
            assertEquals(26, it.readManifest(ManifestQuery()).getOrThrow().sdk?.min?.integer)
            assertEquals(it.readManifest(), it.readManifest(ManifestQuery()))
        }
    }

    @Test fun everyFieldCombinationHasTheSameSetAndCoverageSemantics() {
        val all = ManifestField.entries
        for (bits in 0 until (1 shl all.size)) {
            val selected = all.filter { (bits and (1 shl it.ordinal)) != 0 }
            val expected = selected.toMutableSet()
            if (INTENT_FILTERS in expected) expected += COMPONENTS
            val query = ManifestQuery.of(*selected.toTypedArray())
            assertEquals(expected, query.fields)
            assertEquals(query, selected.fold(ManifestQuery.Identity) { result, field -> result + field })
            assertTrue(ManifestQuery.Full.covers(query))
            assertTrue(query.covers(ManifestQuery.Identity))
            for (field in all) {
                assertEquals(field in expected, field in query)
                assertEquals(field in expected, query.covers(ManifestQuery.of(field)))
                assertFalse(field in (query - field))
            }
        }
    }

    @Test fun fullServesEveryFieldAndNestedSubsetWithoutInflatingAgain() = runTest {
        for (bytes in listOf(baseApk(), declarationsApk())) {
            val xml = Apk.open(bytes).use { it.readEntry("AndroidManifest.xml").getOrThrow() }
            Apk.open(bytes, ApkOptions(outputBytes = xml.size.toLong())).use { apk ->
                val first = apk.readManifest(ManifestQuery.Full).getOrThrow()
                val left = apk.session.budget.outputLeft
                val variants = ManifestField.entries.map { ManifestQuery.of(it) } + listOf(
                    ManifestQuery.Identity, ManifestQuery.Basic, ManifestQuery.Basic + PERMISSIONS + COMPONENTS,
                    ManifestQuery.of(COMPONENTS, METADATA), ManifestQuery.of(PROPERTIES, INTENT_FILTERS),
                    ManifestQuery.Full - STATIC_LIBRARIES, ManifestQuery.Full - METADATA - PROPERTIES,
                )
                for (query in variants) {
                    assertEquals(ApkManifest.read(xml, query), apk.readManifest(query), query.toString())
                }
                assertSame(first, apk.readManifest(ManifestQuery.Full).getOrThrow())
                assertEquals(left, apk.session.budget.outputLeft)
            }
        }
    }

    @Test fun concurrentReadersShareOnlyCompleteResultsAndBoundRetention() = runTest {
        val size = fixtureEntry("AndroidManifest.xml").size.toLong()
        Apk.open(baseApk(), ApkOptions(outputBytes = size)).use { apk ->
            val reads = List(12) { async { apk.readManifest().getOrThrow() } }.awaitAll()
            reads.forEach { assertSame(reads.first(), it) }
            assertEquals(0L, apk.session.budget.outputLeft)
            assertTrue(apk.readManifest(ManifestQuery.Identity).isComplete)
            assertEquals(IssueKind.BUDGET, apk.readManifest(ManifestQuery.Full).issues.single().kind)
            assertSame(reads.first(), apk.readManifest().getOrThrow())
        }
        Apk.open(baseApk(), ApkOptions(outputBytes = size * 2, maxManifestCacheEntries = 1)).use {
            assertTrue(it.readManifest().isComplete)
            assertTrue(it.readManifest(ManifestQuery.of(COMPONENTS)).isComplete)
            assertEquals(IssueKind.BUDGET, it.readManifest().issues.single().kind)
        }
        Apk.open(baseApk(), ApkOptions(outputBytes = size, maxManifestCacheEntries = 0)).use {
            assertTrue(it.readManifest().isComplete)
            assertEquals(IssueKind.BUDGET, it.readManifest().issues.single().kind)
        }
        assertFailsWith<IllegalArgumentException> { ApkOptions(maxManifestCacheEntries = -1) }
    }

    @Test fun incompleteOrCancelledReadsAreRetried() = runTest {
        val xml = fixtureEntry("AndroidManifest.xml").patch(2988 + 36 + 15, 16, 1)
        val bytes = ZipFixture(Member("AndroidManifest.xml".encodeToByteArray(), 8, payload = xml)).bytes
        Apk.open(bytes, ApkOptions(outputBytes = xml.size * 3L)).use {
            repeat(2) { _ -> assertTrue(it.readManifest(ManifestQuery.Full).isPartial) }
            assertTrue(it.readManifest().isComplete)
            assertEquals(0L, it.session.budget.outputLeft)
        }
        val cache = ManifestCache(1)
        val query = ManifestQuery.Basic
        assertFailsWith<CancellationException> {
            cache.read(query) { yield(); throw CancellationException() }
        }
        assertIs<ParseResult.Failure>(cache.read(query) { ParseResult.Failure(ParseIssue(IssueKind.IO, "retry")) })
        assertTrue(cache.read(query) { ApkManifest.read(xml) }.isComplete)
        cache.clear()
        var decoded = false
        cache.read(query) { decoded = true; ApkManifest.read(xml) }
        assertTrue(decoded)
    }

    @Test fun splitTypeSnapshotsProtectCachedIdentities() = runTest {
        // Reuse the UTF-16 slots for "versionName" and "1.2" in the generated binary manifest.
        val xml = fixtureEntry("AndroidManifest.xml").patch(586, 10, 2)
        "splitTypes\u0000".forEachIndexed { index, ch -> xml[588 + index * 2] = ch.code.toByte() }
        "a,b".forEachIndexed { index, ch -> xml[936 + index * 2] = ch.code.toByte() }
        Apk.open(manifestArchive(xml)).use { apk ->
            val types = apk.readManifest().getOrThrow().identity.splitTypes
            assertEquals(setOf("a", "b"), types)
            assertEquals(listOf("a", "b"), types.toList())
            if (types is MutableSet<*>) assertFails { types.clear() }
            val iterator = types.iterator()
            assertEquals("a", iterator.next())
            if (iterator is MutableIterator<*>) assertFails { iterator.remove() }
            assertEquals(setOf("a", "b"), apk.readManifest(ManifestQuery.Identity).getOrThrow().identity.splitTypes)
        }
    }

    @Test fun callersCannotMutateSharedNestedLists() = runTest {
        Apk.open(baseApk()).use { apk ->
            val full = apk.readManifest(ManifestQuery.Full).getOrThrow()
            for (list in listOf(
                full.components!!, full.rootAttributes!!, full.application!!.attributes,
                full.components.first().intentFilters!!.first().actions, full.components.first().metadata!!,
            )) {
                if (list is MutableList<*>) assertFails { list.clear() }
            }
            assertEquals(ApkManifest.read(fixtureEntry("AndroidManifest.xml"), ManifestQuery.Full),
                apk.readManifest(ManifestQuery.Full))
        }
    }
}
