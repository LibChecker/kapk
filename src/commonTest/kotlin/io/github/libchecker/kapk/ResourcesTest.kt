package io.github.libchecker.kapk

import io.github.libchecker.kapk.binary.fixtureEntry
import io.github.libchecker.kapk.zip.Member
import io.github.libchecker.kapk.zip.ZipFixture
import io.github.libchecker.kapk.zip.patch
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val ALIAS = 0x7f020001
private const val NAME = 0x7f020002
private const val TITLE = 0x7f020003

class ResourcesTest {
    @Test
    fun denseAndSparseTablesAgreeOnStringAliasesAndFileReferences() = runTest {
        for (bytes in listOf(baseApk(), modernApk())) {
            Apk.open(bytes).use { apk ->
                val resources = apk.resources
                val application = apk.readManifest().getOrThrow().application!!
                assertEquals(ALIAS, application.label?.reference)
                assertEquals("kapk", resources.resolveString(ALIAS).getOrThrow())
                assertEquals("Application", resources.resolveString(ALIAS, "fr").getOrThrow())
                assertEquals("應用程式", resources.resolveString(NAME, "zh-Hant").getOrThrow())
                assertEquals("café ☕", resources.resolveString(0x7f020000).getOrThrow())
                assertEquals("res/xml/icon.xml", resources.resolveString(application.icon!!.reference!!).getOrThrow())
                assertEquals(42, resources.resolve(0x7f010000).getOrThrow()?.value?.integer)
                val values = resources.values(NAME).getOrThrow()
                assertEquals(setOf(null, "fr", "zh-Hant"), values.map { it.config.locale }.toSet())
                assertTrue(values.all { it.packageName == "dev.kapk.fixture" && it.type == "string" && it.key == "name" })
                assertTrue(resources.values(0x7f020777).getOrThrow().isEmpty())
            }
        }
    }

    @Test
    fun distinguishesExactMatchesFromUnqualifiedFallback() = runTest {
        Apk.open(modernApk()).use { apk ->
            assertEquals(setOf("fr", "fr-CA", "zh-Hant"), apk.resources.locales().getOrThrow())
            assertNull(apk.resources.resolveString(NAME, "fr-CA", fallback = false).getOrThrow())
            val fallback = apk.resources.resolve(NAME, "fr-CA").getOrThrow()!!
            assertNull(fallback.config.locale)
            assertEquals("kapk", fallback.value.text)
            assertEquals("Titre", apk.resources.resolveString(TITLE, "fr-CA", false).getOrThrow())
        }
        Apk.open(canadaApk()).use { apk ->
            assertEquals(setOf("fr-CA"), apk.resources.locales().getOrThrow())
            assertEquals("Titre", apk.resources.resolveString(TITLE, "fr-CA").getOrThrow())
            assertNull(apk.resources.resolveString(TITLE).getOrThrow())
        }
    }

    @Test
    fun storedTableSupportsOnDemandReadsWithNoWholeEntryBuffer() = runTest {
        val apk = Apk.open(baseApk(), ApkOptions(maxBufferBytes = 0, outputBytes = 0))
        apk.use {
            assertIs<ParseResult.Failure>(it.readEntry("resources.arsc"))
            val reads = List(8) { async { apk.resources.resolveString(NAME).getOrThrow() } }
            assertEquals(List(8) { "kapk" }, reads.awaitAll())
        }
        assertFailsWith<IllegalStateException> { apk.resources.locales() }
    }

    @Test
    fun cyclicAndMissingReferencesAreDifferentResults() = runTest {
        val bytes = fixtureEntry("resources.arsc")
        // The second dense entry is a reference to NAME.
        fun archive(target: Long) = ZipFixture(
            Member("resources.arsc".encodeToByteArray(), payload = bytes.patch(868 + 16 + 12, target)),
        ).bytes
        Apk.open(archive(ALIAS.toLong())).use {
            val result = assertIs<ParseResult.Failure>(it.resources.resolve(ALIAS))
            assertEquals(IssueKind.MALFORMED, result.issue.kind)
        }
        Apk.open(archive(0x7f020019)).use {
            val result = assertIs<ParseResult.Partial<ResourceValue?>>(it.resources.resolve(ALIAS))
            assertEquals(IssueKind.MISSING, result.issues.single().kind)
            assertEquals(0x7f020019, result.value?.value?.reference)
        }
    }

    @Test
    fun damagedTableDoesNotPreventIndependentIdentityRead() = runTest {
        val bytes = fixtureEntry("resources.arsc")
        val xml = fixtureEntry("AndroidManifest.xml")
        for (bad in listOf(bytes.patch(8, 2), bytes.patch(140 + 268, 0), bytes.patch(768 + 16, 1))) {
            val fixture = ZipFixture(
                Member("AndroidManifest.xml".encodeToByteArray(), payload = xml),
                Member("resources.arsc".encodeToByteArray(), payload = bad),
            )
            Apk.open(fixture.bytes).use {
                assertIs<ParseResult.Failure>(it.resources.locales())
                assertEquals("dev.kapk.fixture", it.readManifest().getOrThrow().identity.packageName)
            }
        }
    }

    @Test
    fun aCorruptTranslationDoesNotAffectTheDefaultValue() = runTest {
        val bytes = fixtureEntry("resources.arsc")
        val bad = bytes.patch(932 + 100 + 12, 0x7fffffff)
        val fixture = ZipFixture(Member("resources.arsc".encodeToByteArray(), payload = bad))
        Apk.open(fixture.bytes).use { apk ->
            assertEquals("kapk", apk.resources.resolveString(NAME).getOrThrow())
            assertIs<ParseResult.Failure>(apk.resources.values(NAME))
        }
    }

    @Test
    fun normalizesAndroidLegacyLanguageCodesAcrossPlatforms() = runTest {
        val table = fixtureEntry("resources.arsc")
        for ((old, modern) in mapOf("in" to "id", "iw" to "he", "ji" to "yi")) {
            val bytes = table.copyOf()
            old.encodeToByteArray().copyInto(bytes, 1048 + 28)
            val archive = ZipFixture(Member("resources.arsc".encodeToByteArray(), payload = bytes))
            Apk.open(archive.bytes).use {
                assertTrue(modern in it.resources.locales().getOrThrow())
            }
        }
    }
}
