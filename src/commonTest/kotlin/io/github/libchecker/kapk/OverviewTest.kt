package io.github.libchecker.kapk

import io.github.libchecker.kapk.binary.fixtureEntry
import io.github.libchecker.kapk.zip.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlin.test.*

private const val MANIFEST = "AndroidManifest.xml"
private const val TABLE = "resources.arsc"

private class CountedInput(val bytes: ByteArray) : RandomAccessSource {
    override val size = bytes.size.toLong()
    val requests = mutableListOf<Pair<Long, Int>>()
    var cancel = false

    override suspend fun readAt(offset: Long, count: Int): ByteArray {
        if (cancel) throw CancellationException()
        requests += offset to count
        return bytes.copyOfRange(offset.toInt(), offset.toInt() + count)
    }
}

class OverviewTest {
    @Test fun allFieldsMatchIndependentQueriesAndKeepDirectoryOrder() = runTest {
        val mixed = ZipFixture(
            member("assets/data", byteArrayOf(3)), member(MANIFEST, fixtureEntry(MANIFEST), true),
            member("classes2.dex", dexFixture(), true), member("classes.dex", annotatedDex()),
            member("lib/x86/libfoo.so", byteArrayOf(1)), member("lib/x86/sub/other.so", byteArrayOf()),
            member("META-INF/SIGNER.RSA", byteArrayOf(7)), member(TABLE, fixtureEntry(TABLE), true),
            Member("assets/a".encodeToByteArray(), wide = true),
            zip64 = true,
        ).bytes
        val expected = Apk.open(mixed).use {
            ApkOverview(
                it.readManifest().getOrThrow(), it.entries().getOrThrow().size, it.dexFiles().getOrThrow(),
                it.nativeLibraries().getOrThrow(), it.signingInfo().getOrThrow(), it.resources.locales().getOrThrow(),
                it.applicationLabel("fr").getOrThrow(),
            )
        }
        assertEquals(9, expected.entryCount)
        assertEquals("Application", expected.applicationLabel)
        assertEquals("dev.kapk.fixture", expected.identity.packageName)
        assertEquals(listOf("classes2.dex", "classes.dex"), expected.dexFiles.map { it.path })
        assertEquals("libfoo.so", expected.nativeLibraries.single().name)
        assertEquals(setOf(SignatureScheme.V1), expected.signingInfo?.detectedSchemes)
        assertEquals(expected, Apk.overview(mixed, "fr").getOrThrow())
        assertEquals(expected, Apk.overview(CountedInput(mixed), "fr", ApkOptions(selective = true)).getOrThrow())
        Apk.open(mixed).use { apk ->
            val one = async { apk.overview("fr").getOrThrow() }
            val all = async { apk.entries().getOrThrow() }
            assertEquals(expected, one.await())
            assertEquals(9, all.await().size)
            assertEquals(0, apk.entry("assets/data").getOrThrow()?.ordinal)
            assertEquals(expected, apk.overview("fr").getOrThrow())
            assertEquals("kapk", apk.overview().getOrThrow().applicationLabel)
        }
    }

    @Test fun optionalErrorsDoNotDiscardManifestOrOtherEvidence() = runTest {
        val f = ZipFixture(
            member(MANIFEST, fixtureEntry(MANIFEST)), member(TABLE, byteArrayOf(1, 2, 3)),
            member("classes.dex", byteArrayOf(0)), member("classes2.dex", dexFixture()),
            member("lib/x86/libok.so", byteArrayOf(0)),
        )
        val result = Apk.overview(f.bytes)
        assertTrue(result.isPartial)
        assertEquals(2, result.issues.size)
        val value = assertNotNull(result.valueOrNull())
        assertEquals("dev.kapk.fixture", value.identity.packageName)
        assertEquals(0x7f020001, value.manifest.application?.label?.reference)
        assertNull(value.applicationLabel)
        assertEquals("classes2.dex", value.dexFiles.single().path)
        assertEquals("libok.so", value.nativeLibraries.single().name)
        assertEquals(IssueKind.MISSING, Apk.overview(manifestArchive(fixtureEntry(MANIFEST))).issues.single().kind)
        val literal = Apk.overview(manifestArchive(fixtureEntry(MANIFEST, declarationsApk()))).getOrThrow()
        assertEquals("Example", literal.applicationLabel)
        assertTrue(literal.locales.isEmpty())
    }

    @Test fun scansOnceWithoutPublishingAFilteredIndexAndReusesAnExistingIndex() = runTest {
        // Span more than eight pages so a second directory scan cannot hit the entire page cache.
        val names = List(16) { member("assets/$it" + "x".repeat(40000), byteArrayOf(1)) }
        val zip = ZipFixture(member(MANIFEST, fixtureEntry(MANIFEST, declarationsApk())), *names.toTypedArray())
        val input = CountedInput(zip.bytes)
        Apk.borrow(input).use { apk ->
            val middle = zip.central + (zip.end - zip.central) / 2L
            fun passes() = input.requests.count { (at, n) -> middle in at until at + n }
            assertEquals(17, apk.overview().getOrThrow().entryCount)
            assertEquals(1, passes())
            val entries = apk.entries().getOrThrow()
            assertEquals(17, entries.size)
            assertEquals(2, passes())
            assertEquals(16, entries.last().ordinal)
            assertContentEquals(byteArrayOf(1), apk.readEntry(entries.last()).getOrThrow())
            assertEquals("Example", apk.overview().getOrThrow().applicationLabel)
            assertEquals(2, passes())
        }
    }

    @Test fun unicodeRenamesAndSkippedHeadersRemainValidated() = runTest {
        val name = MANIFEST.encodeToByteArray()
        val raw = "hello".encodeToByteArray()
        val alias = u16(0x7075) + u16(5 + name.size) + byteArrayOf(1) + u32(0x3610a686) + name
        val xml = fixtureEntry(MANIFEST, declarationsApk())
        val entry = Member(raw, extra = alias, wide = true, flags = 8, payload = xml)
        assertEquals("Example", Apk.overview(ZipFixture(entry, zip64 = true).bytes).getOrThrow().applicationLabel)
        val duplicate = ZipFixture(entry, member(MANIFEST, xml)).bytes
        assertEquals(IssueKind.AMBIGUOUS, Apk.overview(duplicate).issues.single().kind)
        val table = member(TABLE, fixtureEntry(TABLE))
        val duplicatedTable = Apk.overview(ZipFixture(entry, table, table).bytes)
        assertTrue(duplicatedTable.isPartial)
        assertEquals("Example", duplicatedTable.valueOrNull()?.applicationLabel)
        assertEquals(IssueKind.AMBIGUOUS, duplicatedTable.issues.single().kind)
        val broken = Member("unrelated".encodeToByteArray(), extra = u16(10) + u16(5) + byteArrayOf(0))
        assertEquals(IssueKind.MALFORMED, Apk.overview(ZipFixture(entry, broken).bytes).issues.single().kind)
        assertEquals(IssueKind.BUDGET, Apk.overview(ZipFixture(entry).bytes, options = ApkOptions(maxNameBytes = 5))
            .issues.single().kind)
    }

    @Test fun localHeadersStayBoundedAndFailuresPropagate() = runTest {
        val large = ByteArray(250000)
        val f = ZipFixture(
            member("lib/x86/libfoo.so", large),
            member(MANIFEST, fixtureEntry(MANIFEST, declarationsApk())),
        )
        val input = CountedInput(f.bytes)
        assertEquals(1, Apk.overview(input).getOrThrow().nativeLibraries.size)
        assertTrue(input.requests.any { (at, count) -> at == 0L && count in 30..4096 })
        assertFalse(input.requests.any { (at, count) -> at == 0L && count > 4096 })
        val damaged = Apk.overview(f.bytes.patch(0, 0))
        assertTrue(damaged.isPartial)
        assertEquals("Example", damaged.valueOrNull()?.applicationLabel)
        val apk = Apk.borrow(input)
        input.cancel = true
        assertFailsWith<CancellationException> { apk.overview() }
        apk.close()
        assertFailsWith<IllegalStateException> { apk.overview() }
        assertEquals(IssueKind.MISSING, Apk.overview(ZipFixture().bytes).issues.single().kind)
    }
}
