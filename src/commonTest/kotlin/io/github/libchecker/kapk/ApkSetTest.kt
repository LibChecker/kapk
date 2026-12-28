package io.github.libchecker.kapk

import io.github.libchecker.kapk.binary.fixtureEntry
import io.github.libchecker.kapk.zip.Member
import io.github.libchecker.kapk.zip.ZipFixture
import io.github.libchecker.kapk.zip.patch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ApkSetTest {
    @Test
    fun selectsExactSplitBeforeDefaultAndPreservesProvenance() = runTest {
        Apk.open(baseApk()).use { base ->
            Apk.open(canadaApk()).use { split ->
                val set = ApkSet.borrow(base, listOf(split)).getOrThrow()
                assertEquals(listOf(null, "config.fr_rCA"), set.members.map { it.identity.splitName })
                assertEquals(setOf("fr", "zh-Hant", "fr-CA"), set.locales().getOrThrow())
                val translated = set.resolve(0x7f020003, "fr-CA").getOrThrow()!!
                assertEquals("Titre", translated.value.text)
                assertEquals("config.fr_rCA", translated.splitName)
                assertNull(set.resolve(0x7f020003, "en").getOrThrow()!!.splitName)
                assertEquals("Title", set.resolve(0x7f020003, "en").getOrThrow()!!.value.text)
            }
            assertEquals("Title", base.resources.resolveString(0x7f020003).getOrThrow())
        }
    }

    @Test
    fun rejectsWrongBaseDuplicateMissingDependenciesAndVersionMismatch() = runTest {
        Apk.open(baseApk()).use { base ->
            Apk.open(canadaApk()).use { split ->
                assertIs<ParseResult.Failure>(ApkSet.borrow(split))
                assertIs<ParseResult.Failure>(ApkSet.borrow(base, listOf(split, split)))
                assertIs<ParseResult.Failure>(ApkSet.borrow(base, listOf(base)))
                val xml = fixtureEntry("AndroidManifest.xml")
                Apk.open(manifestArchive(xml.patch(2176 + 36 + 16, 43))).use { other ->
                    assertIs<ParseResult.Failure>(ApkSet.borrow(other, listOf(split)))
                }
            }
            Apk.open(featureApk()).use { feature ->
                val issue = assertIs<ParseResult.Failure>(ApkSet.borrow(base, listOf(feature))).issue
                assertEquals(IssueKind.MISSING, issue.kind)
                assertTrue(issue.message.contains("feature.core"))
            }
        }
    }

    @Test
    fun cyclicFeatureDependencyCannotBeSelected() = runTest {
        val xml = fixtureEntry("AndroidManifest.xml", featureApk())
        val from = "feature.core".map { it.code.toByte() }.flatMap { listOf(it, 0.toByte()) }.toByteArray()
        val offset = (0..xml.size - from.size).first { xml.copyOfRange(it, it + from.size).contentEquals(from) }
        "feature.maps".forEachIndexed { i, c -> xml[offset + 2 * i] = c.code.toByte() }
        Apk.open(baseApk()).use { base ->
            Apk.open(manifestArchive(xml)).use { cyclic ->
                val error = assertIs<ParseResult.Failure>(ApkSet.borrow(base, listOf(cyclic)))
                assertTrue(error.issue.message.contains("Cyclic"))
            }
        }
    }

    @Test
    fun nativeEvidenceKeepsSplitSourceAndInvalidEntryIsPartial() = runTest {
        val xml = fixtureEntry("AndroidManifest.xml", canadaApk())
        val f = ZipFixture(
            Member("lib/x86/libbroken.so".encodeToByteArray()),
            Member("lib/arm64-v8a/libvalid.so".encodeToByteArray()),
            Member("AndroidManifest.xml".encodeToByteArray(), payload = xml),
        )
        Apk.open(baseApk()).use { base ->
            Apk.open(f.bytes.patch(0, 0)).use { split ->
                val result = ApkSet.borrow(base, listOf(split)).getOrThrow().nativeLibraries()
                val lib = assertIs<ParseResult.Partial<List<NativeLibrary>>>(result).value.single()
                assertEquals("libvalid.so", lib.name)
                assertEquals("config.fr_rCA", lib.splitName)
            }
        }
    }
}
