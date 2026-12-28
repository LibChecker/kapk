package io.github.libchecker.kapk

import io.github.libchecker.kapk.binary.fixtureEntry
import io.github.libchecker.kapk.zip.Member
import io.github.libchecker.kapk.zip.ZipFixture
import io.github.libchecker.kapk.zip.patch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

internal fun manifestArchive(xml: ByteArray) =
    ZipFixture(Member("AndroidManifest.xml".encodeToByteArray(), payload = xml)).bytes

class ManifestTest {
    @Test
    fun identityBasicAndFullShareTheIndexAndPreserveScopes() = runTest {
        Apk.open(baseApk()).use { apk ->
            val id = apk.readManifest(ManifestQuery.Identity).getOrThrow()
            assertEquals("dev.kapk.fixture", id.identity.packageName)
            assertEquals(8589934634L, id.identity.versionCode)
            assertEquals("1.2", id.identity.versionName?.text)
            assertNull(id.application)
            assertNull(id.components)
            val basic = apk.readManifest().getOrThrow()
            assertEquals(id.identity, basic.identity)
            assertEquals(26, basic.sdk?.min?.integer)
            assertEquals(35, basic.sdk?.target?.integer)
            assertEquals(0x7f020001, basic.application?.label?.reference)
            assertEquals(false, basic.application?.extractNativeLibs)
            assertNull(basic.permissions)
            val full = apk.readManifest(ManifestQuery.Full).getOrThrow()
            assertEquals(id.identity, full.identity)
            assertEquals(2, full.permissions?.size)
            assertEquals(32, full.permissions?.last()?.maxSdk)
            assertEquals(false, full.features?.single()?.required)
            assertEquals(17, full.applicationMetadata?.single()?.value?.integer)
            val components = full.components!!
            assertEquals(ComponentKind.entries, components.map { it.kind })
            assertEquals("dev.kapk.fixture.Main", components[0].qualifiedName)
            assertEquals("main", components[0].metadata?.single()?.value?.text)
            val filter = components[0].intentFilters!!.single()
            assertEquals(7, filter.priority)
            assertEquals(listOf("android.intent.action.VIEW"), filter.actions)
            assertEquals(listOf("android.intent.category.DEFAULT"), filter.categories)
            assertEquals("kapk.example", filter.data.single().single { it.name.local == "host" }.value.text)
            assertEquals(".Main", components[1].targetActivity)
            assertEquals("dev.kapk.fixture.Sync", components[2].qualifiedName)
            assertEquals(false, components[2].enabled)
            assertEquals(":worker", components[2].process)
            assertEquals("dev.kapk.Receiver", components[3].qualifiedName)
            assertEquals("dev.kapk.fixture.data", components[4].authorities)
            assertTrue(components.drop(1).all { it.metadata!!.isEmpty() && it.intentFilters!!.isEmpty() })
        }
    }

    @Test
    fun distinguishesEmptyFromUnrequestedAndRetainsSplitName() = runTest {
        Apk.open(canadaApk()).use { apk ->
            val result = apk.readManifest(ManifestQuery(components = true)).getOrThrow()
            assertEquals("config.fr_rCA", result.identity.splitName)
            assertEquals(emptyList(), result.components)
            assertNull(result.permissions)
            assertEquals(false, apk.readManifest().getOrThrow().application?.hasCode)
        }
    }

    @Test
    fun customSourceUsesSelectiveScanAndRemainsBorrowed() = runTest {
        val bytes = baseApk()
        val input = object : RandomAccessSource {
            override val size = bytes.size.toLong()
            override suspend fun readAt(offset: Long, count: Int) =
                bytes.copyOfRange(offset.toInt(), offset.toInt() + count)
        }
        val apk = Apk.borrow(input, ApkOptions(selective = true))
        val basic = apk.use { it.readManifest().getOrThrow() }
        assertEquals(basic, Apk.inspect(bytes).getOrThrow())
        assertContentEquals(bytes, input.readAt(0, bytes.size))
        assertFailsWith<IllegalStateException> { apk.readManifest() }
    }

    @Test
    fun missingCriticalDuplicateBudgetAndCancellationStayDistinct() = runTest {
        val entry = Member("AndroidManifest.xml".encodeToByteArray())
        suspend fun failure(bytes: ByteArray, options: ApkOptions = ApkOptions()) =
            assertIs<ParseResult.Failure>(Apk.inspect(bytes, options)).issue.kind
        assertEquals(IssueKind.MISSING, failure(ZipFixture().bytes))
        assertEquals(IssueKind.AMBIGUOUS, failure(ZipFixture(entry, entry).bytes))
        assertEquals(IssueKind.MALFORMED, failure(ZipFixture(entry).bytes))
        assertEquals(IssueKind.BUDGET, failure(baseApk(), ApkOptions(maxManifestBytes = 16)))
        assertEquals(IssueKind.BUDGET, failure(baseApk(), ApkOptions(outputBytes = 1)))
        assertEquals(IssueKind.BUDGET, failure(baseApk(), ApkOptions(inputBytes = 1)))
        assertFailsWith<CancellationException> {
            Apk.borrow(object : RandomAccessSource {
                override val size = 2048L
                override suspend fun readAt(offset: Long, count: Int): ByteArray = throw CancellationException()
            })
        }
    }

    @Test
    fun skipsInvalidComponentAndMarksOnlyTheRequestedQueryPartial() = runTest {
        val xml = fixtureEntry("AndroidManifest.xml")
        // Change the activity name from a string to an integer.
        val bytes = manifestArchive(xml.patch(2988 + 36 + 15, 16, 1))
        Apk.open(bytes).use { apk ->
            assertIs<ParseResult.Complete<*>>(apk.readManifest())
            val result = assertIs<ParseResult.Partial<ApkManifest>>(apk.readManifest(ManifestQuery.Full))
            assertEquals(4, result.value.components?.size)
            assertEquals(IssueKind.MALFORMED, result.issues.single().kind)
            assertFailsWith<ApkException> { result.getOrThrow() }
        }
    }

    @Test
    fun packageIdentityRequiresTheUnqualifiedRootAttribute() = runTest {
        val xml = fixtureEntry("AndroidManifest.xml")
        val packageNs = 2176 + 36 + 5 * 20
        val qualified = xml.copyOf()
        xml.copyInto(qualified, packageNs, 2176 + 36, 2176 + 40)
        val result = Apk.inspect(manifestArchive(qualified))
        assertEquals(IssueKind.MALFORMED, assertIs<ParseResult.Failure>(result).issue.kind)
    }

    @Test
    fun invalidStringIndexLeavesSiblingComponentsReadable() = runTest {
        val xml = fixtureEntry("AndroidManifest.xml").patch(2988 + 36 + 16, 99999)
        Apk.open(manifestArchive(xml)).use { apk ->
            assertIs<ParseResult.Complete<*>>(apk.readManifest(ManifestQuery.Identity))
            val result = assertIs<ParseResult.Partial<ApkManifest>>(apk.readManifest(ManifestQuery.Full))
            assertEquals("dev.kapk.fixture.Data", result.value.components!!.last().qualifiedName)
            assertTrue(result.issues.all { it.kind == IssueKind.MALFORMED })
        }
    }

    @Test
    fun onlyCompleteIdentityIsReusedWithinAnOpenArchive() = runTest {
        val apk = Apk.open(baseApk())
        apk.use {
            val first = it.readManifest(ManifestQuery.Identity).getOrThrow()
            val remaining = it.session.budget.outputLeft
            assertEquals(first, it.readManifest(ManifestQuery.Identity).getOrThrow())
            assertEquals(remaining, it.session.budget.outputLeft)
            assertEquals(5, it.readManifest(ManifestQuery.Full).getOrThrow().components!!.size)
            assertTrue(it.session.budget.outputLeft < remaining)
        }
        assertFailsWith<IllegalStateException> { apk.readManifest(ManifestQuery.Identity) }
    }
}
