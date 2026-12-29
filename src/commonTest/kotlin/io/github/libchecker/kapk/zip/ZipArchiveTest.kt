package io.github.libchecker.kapk.zip

import io.github.libchecker.kapk.ApkEntry
import io.github.libchecker.kapk.ApkException
import io.github.libchecker.kapk.IssueKind
import io.github.libchecker.kapk.io.ArchiveSource
import io.github.libchecker.kapk.io.BudgetExceeded
import io.github.libchecker.kapk.io.Limit
import io.github.libchecker.kapk.io.ReadBudget
import io.github.libchecker.kapk.io.ReadSession
import io.github.libchecker.kapk.io.withFixture
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

private suspend fun withZip(bytes: ByteArray, test: suspend (ZipArchive) -> Unit) {
    withFixture(bytes) { source ->
        ReadSession(source, ReadBudget(4_000_000, 1024, maxWindowBytes = 53), pageSize = 31).use {
            test(ZipArchive.open(it.root))
        }
    }
}

private suspend fun ZipArchive.text(entry: ApkEntry): String {
    val bytes = mutableListOf<Byte>()
    readTo(entry) { bytes.addAll(it.toList()) }
    return bytes.toByteArray().decodeToString()
}

class ZipArchiveTest {
    private val manifest = "AndroidManifest.xml".encodeToByteArray()
    private val dex = "classes.dex".encodeToByteArray()

    @Test
    fun storedReadCopiesUnalignedPagesAndChecksTheWholeEntry() = runTest {
        val payload = ByteArray(1173) { (it * 17).toByte() }
        val bytes = ZipFixture(Member(dex, payload = payload), Member(manifest, payload = byteArrayOf())).bytes
        withZip(bytes) { zip ->
            val index = zip.index()
            val entry = index.find("classes.dex")!!
            assertContentEquals(payload, zip.readBytes(entry, payload.size))
            assertContentEquals(byteArrayOf(), zip.readBytes(index.find("AndroidManifest.xml")!!, 0))
            bytes[zip.dataOffset(entry).toInt() + payload.lastIndex]++
        }
        withZip(bytes) { zip ->
            val entry = zip.index().find("classes.dex")!!
            val failure = assertFailsWith<ApkException> { zip.readBytes(entry, payload.size) }
            assertEquals(IssueKind.INTEGRITY, failure.issue.kind)
        }
    }

    @Test
    fun selectiveAndIndexedReadsPreserveDirectoryOrderAndOffsets() = runTest {
        val fixture = ZipFixture(Member(manifest), Member(dex, method = 8, flags = 8))
        withZip(fixture.bytes) { zip ->
            assertEquals(fixture.central.toLong(), zip.directory.offset)
            val selected = zip.select { it.name == "classes.dex" }.single()
            assertEquals("hello", zip.text(selected))
            val index = zip.index()
            assertEquals(listOf("AndroidManifest.xml", "classes.dex"), index.entries.map { it.name })
            val stored = index.find("AndroidManifest.xml")!!
            assertEquals((30 + manifest.size + 5).toLong(), zip.dataOffset(stored))
            assertEquals("hello", zip.text(stored))
            assertSame(index.entries.last(), zip.select { it.method == 8 }.single())
            assertNull(index.find("missing"))
        }
    }

    @Test
    fun indexIsBuiltOnceAndSurvivesPageEviction() = runTest {
        val fixture = ZipFixture(Member(dex), Member(manifest))
        withFixture(fixture.bytes) { source ->
            val budget = ReadBudget(10000, 0)
            ReadSession(source, budget, pageSize = 23, maxPages = 1).use {
                val zip = ZipArchive.open(it.root)
                val indices = List(8) { async { zip.index() } }.awaitAll()
                indices.forEach { index -> assertSame(indices.first(), index) }
                val left = budget.inputLeft
                assertEquals(2, zip.select { true }.size)
                assertSame(indices.first(), zip.index())
                assertEquals(left, budget.inputLeft)
            }
        }
    }

    @Test
    fun duplicateNamesRemainDistinctAndExactLookupIsAmbiguous() = runTest {
        withZip(ZipFixture(Member(manifest), Member(manifest)).bytes) { zip ->
            val index = zip.index()
            assertFailsWith<AmbiguousEntry> { index.find("AndroidManifest.xml") }
            assertEquals(listOf(0, 1), index.entries.map { it.ordinal })
            assertTrue(zip.dataOffset(index.entries[0]) < zip.dataOffset(index.entries[1]))
            index.entries.first().rawName().fill(0)
            assertEquals("hello", zip.text(index.entries.first()))
        }
    }

    @Test
    fun zip64SizesOffsetsAndUnsignedDescriptor() = runTest {
        val fixture = ZipFixture(
            Member(manifest, wide = true), Member(dex, offsetOnly = true),
            Member("x".encodeToByteArray(), 8, 8, wide = true, signedDescriptor = false),
            zip64 = true,
        )
        withZip(fixture.bytes.patch(fixture.end + 16, fixture.central.toLong())) { zip ->
            assertTrue(zip.directory.zip64)
            assertEquals(3, zip.index().entries.size)
            for (entry in zip.index().entries) assertEquals("hello", zip.text(entry))
        }
    }

    @Test
    fun zip64SupportsOffsetsBeyondFourGiBWithoutAllocatingThePrefix() = runTest {
        val prefix = 0x100000009L
        val fixture = ZipFixture(Member(dex, offsetOnly = true), zip64 = true, prefix = prefix)
        withFixture(fixture.bytes) { input ->
            val sparse = object : ArchiveSource by input {
                override val size = prefix + input.size
                override suspend fun readAt(offset: Long, count: Int): ByteArray {
                    val zeros = (prefix - offset).coerceIn(0L, count.toLong()).toInt()
                    if (zeros == count) return ByteArray(count)
                    return ByteArray(zeros) + input.readAt(offset + zeros - prefix, count - zeros)
                }
            }
            ReadSession(sparse, ReadBudget(200000, 0)).use {
                val zip = ZipArchive.open(it.root)
                val entry = zip.index().entries.single()
                assertEquals(prefix, entry.localHeaderOffset)
                assertEquals("hello", zip.text(entry))
            }
        }
    }

    @Test
    fun rejectsZip64ExtraThatWouldConsumeTheNextField() = runTest {
        val fixture = ZipFixture(Member(dex, offsetOnly = true, extra = ByteArray(8)), zip64 = true)
        withZip(fixture.bytes.patch(fixture.central + 46 + dex.size + 2, 4, 2)) { zip ->
            assertFailsWith<IllegalArgumentException> { zip.index() }
        }
    }

    @Test
    fun findsEndBeforeMaximumCommentAndIgnoresFalseSignature() = runTest {
        val comment = ByteArray(65535).patch(65535 - 22, 0x06054b50)
        val fixture = ZipFixture(Member(dex), comment = comment)
        withFixture(fixture.bytes) { input ->
            ReadSession(input, ReadBudget(200000, 0)).use {
                assertEquals("classes.dex", ZipArchive.open(it.root).index().entries.single().name)
            }
        }
        withZip(ZipFixture().bytes) { assertTrue(it.index().entries.isEmpty()) }
    }

    @Test
    fun rejectsBadLocatorTruncationAndMultiDiskMetadata() = runTest {
        val f = ZipFixture(Member(dex), zip64 = true)
        for (broken in listOf(
            f.bytes.patch(f.end - 12, (f.end64 + 1).toLong(), 8),
            f.bytes.patch(f.end64 + 4, 45, 8),
            f.bytes.patch(f.end64 + 48, -1, 8),
            f.bytes.patch(f.end - 4, 2),
            f.bytes.copyOf(f.end + 21),
        )) {
            assertFailsWith<IllegalArgumentException> { withZip(broken) { it.index() } }
        }
    }

    @Test
    fun malformedSecondRecordDoesNotPublishPartialResults() = runTest {
        val f = ZipFixture(Member(dex), Member(manifest))
        withZip(f.bytes.patch(f.central + 46 + dex.size + 1, 0)) { zip ->
            repeat(2) { assertFailsWith<IllegalArgumentException> { zip.index() } }
            assertFailsWith<IllegalArgumentException> { zip.select { it.ordinal == 0 } }
        }
    }

    @Test
    fun rejectsMismatchedLocalDataAndCorruptBodies() = runTest {
        val f = ZipFixture(Member(dex))
        for (broken in listOf(f.bytes.patch(30, 0), f.bytes.patch(18, 99))) {
            withZip(broken) { zip ->
                val entry = zip.index().entries.single()
                assertFailsWith<IllegalArgumentException> { zip.text(entry) }
            }
        }
    }

    @Test
    fun reportsChecksumFailureAfterStreaming() = runTest {
        val f = ZipFixture(Member(dex))
        withZip(f.bytes.patch(f.central - 4, 0)) { zip ->
            val failure = assertFailsWith<ApkException> { zip.text(zip.index().entries.single()) }
            assertEquals(IssueKind.INTEGRITY, failure.issue.kind)
        }
    }

    @Test
    fun enforcesLimitsAndRejectsUnsupportedReads() = runTest {
        val f = ZipFixture(Member(dex, method = 12), Member(manifest, flags = 1))
        withFixture(f.bytes) { source ->
            ReadSession(source, ReadBudget(10000, 0)).use {
                val root = it.root
                assertEquals(Limit.ENTRIES, assertFailsWith<BudgetExceeded> {
                    ZipArchive.open(root, maxEntries = 1)
                }.limit)
                assertEquals(Limit.NAMES, assertFailsWith<BudgetExceeded> {
                    ZipArchive.open(root, maxNameBytes = dex.size.toLong()).index()
                }.limit)
                val zip = ZipArchive.open(root)
                for (entry in zip.index().entries) {
                    assertFailsWith<UnsupportedOperationException> { zip.text(entry) }
                    assertFailsWith<IllegalArgumentException> { ZipArchive.open(root).dataOffset(entry) }
                }
            }
        }
    }

    @Test
    fun indexedNamesPreserveBytesAndRejectAllDuplicateOccurrences() = runTest {
        val paths = listOf("a", "classes.dex", "res/图标.png", "assets/" + "b".repeat(4096), "a\u0000b")
        val members = paths.map { Member(it.encodeToByteArray()) }
        withZip(ZipFixture(*members.toTypedArray(), Member(dex), Member(dex)).bytes) { zip ->
            val index = zip.index()
            for ((n, path) in paths.withIndex()) {
                val entry = index.entries[n]
                val raw = entry.rawName()
                assertContentEquals(path.encodeToByteArray(), raw)
                raw.fill(0)
                assertContentEquals(path.encodeToByteArray(), entry.rawName())
                assertEquals("hello", zip.text(entry))
                if (path != "classes.dex") assertSame(entry, index.find(path))
            }
            assertFailsWith<AmbiguousEntry> { index.find("classes.dex") }
            assertEquals(3, index.entries.count { it.name == "classes.dex" })
        }
    }

    @Test
    fun verifiesUnicodePathChecksumAndKeepsRawNames() = runTest {
        val unicode = "assets/π".encodeToByteArray()
        val extra = u16(0x7075) + u16(5 + unicode.size) + byteArrayOf(1) +
            u32(0x3610a686) + unicode
        val raw = "hello".encodeToByteArray()
        withZip(ZipFixture(Member(raw, extra = extra), Member(dex, extra = extra)).bytes) { zip ->
            assertEquals(0, zip.find("assets/π")!!.ordinal)
            val index = zip.index()
            assertContentEquals(raw, index.find("assets/π")!!.rawName())
            assertEquals(1, index.find("classes.dex")!!.ordinal)
        }
    }

    @Test
    fun asciiAndStrictUtf8NamesRemainDistinct() = runTest {
        val names = listOf("assets/plain", "assets/λ", "assets/字", "assets/📦", "assets/�")
        val invalid = "assets/".encodeToByteArray() + byteArrayOf(0xc0.toByte(), 0xaf.toByte())
        val members = names.map { Member(it.encodeToByteArray()) } + Member(invalid)
        withZip(ZipFixture(*members.toTypedArray()).bytes) { zip ->
            for ((ordinal, name) in names.withIndex()) assertEquals(ordinal, zip.find(name)?.ordinal)
            val index = zip.index()
            assertEquals(names + listOf(null), index.entries.map { it.name })
            assertContentEquals(invalid, index.entries.last().rawName())
        }
    }

    @Test
    fun selectiveMissWithExtrasStillChecksNamesZip64AndRecordBounds() = runTest {
        val timestamp = u16(0x5455) + u16(5) + ByteArray(5)
        val ntfs = u16(0xa) + u16(4) + ByteArray(4)
        val wanted = "AndroidManifest.xml"
        val f = ZipFixture(
            Member(dex, wide = true, extra = timestamp),
            Member("other".encodeToByteArray(), extra = timestamp + ntfs),
            Member(manifest, extra = ntfs),
            zip64 = true,
        )
        withZip(f.bytes) { zip ->
            val hit = zip.find(wanted)!!
            assertEquals(2, hit.ordinal)
            assertEquals("hello", zip.text(hit))
            assertNull(zip.find("absent"))
            assertEquals(zip.index().find(wanted)?.ordinal, hit.ordinal)
        }
        val zip64 = u16(1) + u16(0)
        for (extra in listOf(timestamp + byteArrayOf(1), ntfs.patch(2, 5, 2), zip64 + zip64)) {
            withZip(ZipFixture(Member(dex, extra = extra), Member(manifest)).bytes) { zip ->
                assertFailsWith<IllegalArgumentException> { zip.find(wanted) }
                assertFailsWith<IllegalArgumentException> { zip.index() }
            }
        }
        val alias = u16(0x7075) + u16(5 + manifest.size) + byteArrayOf(1) + u32(0x3610a686) + manifest
        val raw = "hello".encodeToByteArray()
        val duplicate = ZipFixture(Member(raw, extra = ntfs + alias), Member(manifest, extra = timestamp))
        withZip(duplicate.bytes) { zip ->
            assertFailsWith<AmbiguousEntry> { zip.find(wanted) }
            assertFailsWith<AmbiguousEntry> { zip.index().find(wanted) }
        }
        withFixture(duplicate.bytes) { source ->
            ReadSession(source, ReadBudget(10000, 0)).use {
                val zip = ZipArchive.open(it.root, maxNameBytes = 24)
                assertFailsWith<BudgetExceeded> { zip.find("absent") }
            }
        }
    }

    @Test
    fun checksStoredDescriptorAndLimitsMaterialization() = runTest {
        val f = ZipFixture(Member(dex, flags = 8))
        withZip(f.bytes) { zip ->
            val entry = zip.index().entries.single()
            assertEquals(5L, zip.storedSource(entry).size)
            assertFailsWith<BudgetExceeded> { zip.readBytes(entry, 4) }
            assertEquals("hello", zip.readBytes(entry, 5).decodeToString())
        }
        withZip(f.bytes.patch(f.central - 4, 7)) { zip ->
            assertFailsWith<IllegalArgumentException> { zip.dataOffset(zip.index().entries.single()) }
        }
    }

    @Test
    fun scanCancellationPropagatesAndRetryBuildsACompleteIndex() = runTest {
        withZip(ZipFixture(Member(dex), Member(manifest)).bytes) { zip ->
            assertFailsWith<CancellationException> {
                zip.select { throw CancellationException("stop") }
            }
            assertEquals(2, zip.index().entries.size)
        }
    }

    @Test
    fun exactScanValidatesSkippedHeadersAndMatchesAcrossWindows() = runTest {
        val f = ZipFixture(Member("abc".encodeToByteArray()), Member(dex), Member(manifest))
        withZip(f.bytes) { zip ->
            assertEquals(2, zip.find("AndroidManifest.xml")!!.ordinal)
            assertEquals("hello", zip.text(zip.find("classes.dex")!!))
            assertNull(zip.find("assets/unknown"))
        }
        withZip(f.bytes.patch(f.central + 42, 0xffffffff)) { zip ->
            assertFailsWith<IllegalArgumentException> { zip.find("AndroidManifest.xml") }
        }
    }
}
