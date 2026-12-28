package io.github.libchecker.kapk

import io.github.libchecker.kapk.binary.fixtureEntry
import io.github.libchecker.kapk.zip.ZipFixture
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlin.test.*

internal fun flatSetBytes() = ZipFixture(
    member("base.apk", baseApk()), member("split_fr.apk", canadaApk(), true),
).bytes

class ApplicationResourcesTest {
    @Test fun typedStringsDistinguishAbsentLiteralAndUnresolvedValues() = runTest {
        val apk = Apk.open(baseApk())
        apk.use {
            val resources: ResourceResolver = it.resources
            assertNull(resources.resolveString(null).getOrThrow())
            assertNull(resources.resolveString(AndroidValue(1, 0)).getOrThrow())
            assertEquals("", resources.resolveString(AndroidValue(3, 0, "")).getOrThrow())
            assertEquals("Application", resources.resolveString(AndroidValue(1, 0x7f020001), "fr").getOrThrow())
            val missing = resources.resolveString(AndroidValue(1, 0x7f020777, "raw"))
            assertTrue(missing.isPartial)
            assertEquals(IssueKind.MISSING, missing.issues.single().kind)
            assertNull(missing.valueOrNull())
            assertEquals(IssueKind.UNSUPPORTED, resources.resolveString(AndroidValue(2, 42, "raw")).issues.single().kind)
            assertEquals(IssueKind.MALFORMED, resources.resolveString(AndroidValue(3, 42)).issues.single().kind)
            assertNull(it.applicationLabel("fr-CA", fallback = false).getOrThrow())
            assertEquals("kapk", it.applicationLabel("fr-CA").getOrThrow())
            assertEquals("res/xml/icon.xml", it.applicationIconPath().getOrThrow())
        }
        assertFailsWith<IllegalStateException> { apk.resources.resolveString(AndroidValue(3, 0, "literal")) }
    }

    @Test fun literalLabelsNeedNoTableAndIconPathsMustExist() = runTest {
        val literal = fixtureEntry("AndroidManifest.xml", declarationsApk())
        Apk.open(manifestArchive(literal)).use {
            assertEquals("Example", it.applicationLabel("fr").getOrThrow())
            assertNull(it.applicationIconPath().getOrThrow())
        }
        val f = ZipFixture(
            member("AndroidManifest.xml", fixtureEntry("AndroidManifest.xml")),
            member("resources.arsc", fixtureEntry("resources.arsc")),
        )
        Apk.open(f.bytes).use { apk ->
            assertEquals(IssueKind.MISSING, apk.applicationIconPath().issues.single().kind)
        }
    }

    @Test fun oneResolverSurfaceKeepsSplitAttributionAndReleasesNestedMembers() = runTest {
        val archives = mutableListOf<ApkArchive>()
        val result = Apk.withSet(flatSetBytes(), DeviceSpec(35)) { set ->
            archives += set.members.map { it.archive }
            val resources: ResourceResolver = set.resources
            assertEquals(set.locales(), resources.locales())
            assertEquals(set.resolve(0x7f020003, "fr-CA"), resources.resolve(0x7f020003, "fr-CA"))
            val variants = resources.values(0x7f020003).getOrThrow()
            assertTrue(variants.any { it.splitName == null && it.config.locale == null })
            assertEquals("config.fr_rCA", variants.single { it.config.locale == "fr-CA" }.splitName)
            assertEquals("Titre", resources.resolveString(AndroidValue(1, 0x7f020003), "fr-CA").getOrThrow())
            assertEquals("Application", set.applicationLabel("fr").getOrThrow())
            assertEquals("res/xml/icon.xml", set.applicationIconPath().getOrThrow())
            set.resources.resolveString(0x7f020003, "fr-CA")
        }
        assertEquals("Titre", result.getOrThrow())
        assertEquals(2, archives.size)
        for (archive in archives) assertFailsWith<IllegalStateException> { archive.readManifest() }
    }

    @Test fun malformedSplitKeepsUsableValuesAndDiagnostics() = runTest {
        val split = ZipFixture(
            member("AndroidManifest.xml", fixtureEntry("AndroidManifest.xml", canadaApk())),
            member("resources.arsc", byteArrayOf(1, 2, 3)),
        )
        val f = ZipFixture(member("base.apk", baseApk()), member("split_fr.apk", split.bytes))
        val result = Apk.withSet(f.bytes) { it.resources.values(0x7f020003) }
        assertTrue(result.isPartial)
        assertTrue(result.issues.single().message.startsWith("config.fr_rCA:"))
        assertTrue(result.valueOrNull().orEmpty().any { it.value.text == "Title" })
    }

    @Test fun xapkBorrowingAndFailurePathsCloseChildrenWithoutSwallowingExceptions() = runTest {
        val json = """{"package_name":"dev.kapk.fixture","version_code":42}"""
        val bytes = ZipFixture(
            member("manifest.json", json.encodeToByteArray()), member("dev.kapk.fixture.apk", baseApk()),
        ).bytes
        val input = object : RandomAccessSource {
            override val size = bytes.size.toLong()
            override suspend fun readAt(offset: Long, count: Int) =
                bytes.copyOfRange(offset.toInt(), offset.toInt() + count)
        }
        for (error in listOf(IllegalArgumentException("consumer"), CancellationException("cancel"))) {
            var child: ApkArchive? = null
            val thrown = assertFails {
                Apk.withSet<Unit>(input) {
                    child = it.base.archive
                    throw error
                }
            }
            assertSame(error, thrown)
            assertFailsWith<IllegalStateException> { assertNotNull(child).entries() }
        }
        assertEquals("kapk", Apk.withSet(input) { it.applicationLabel() }.getOrThrow())
        assertEquals(IssueKind.BUDGET, Apk.withSet<Unit>(input, options = ApkOptions(maxNestedApks = 0)) {
            fail("The block must not run after selection fails")
        }.issues.single().kind)
        assertContentEquals(bytes, input.readAt(0, bytes.size))
    }
}
