package io.github.libchecker.kapk

import io.github.libchecker.kapk.zip.Crc32
import io.github.libchecker.kapk.zip.Member
import io.github.libchecker.kapk.zip.ZipFixture
import io.github.libchecker.kapk.zip.patch
import io.github.libchecker.kapk.zip.u16
import io.github.libchecker.kapk.zip.u32
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlin.test.*

class EntryQueriesTest {
    private fun alias(raw: String, decoded: String): Member {
        val path = raw.encodeToByteArray()
        val name = decoded.encodeToByteArray()
        val crc = Crc32().apply { update(path) }.value
        return Member(path, extra = u16(0x7075) + u16(5 + name.size) + byteArrayOf(1) + u32(crc) + name)
    }

    @Test fun literalNamesPreserveAliasesDuplicatesAndOrder() = runTest {
        val input = ZipFixture(
            Member(byteArrayOf(-1)), member("assets/", byteArrayOf()), alias("x", "assets/子/a.so"),
            member("assets/b.SO", byteArrayOf()), member("assets/子/a.so", byteArrayOf(1)),
            member("assets2/a.so", byteArrayOf()), alias("assets/hidden.so", "notes"),
            member("子/😀.so", byteArrayOf()), zip64 = true,
        )
        for (selective in listOf(false, true)) {
            Apk.open(input.bytes, ApkOptions(selective = selective)).use { apk ->
                repeat(2) {
                    assertEquals(listOf(2, 4, 5, 7), apk.entriesWithSuffix(".so").getOrThrow().map { it.ordinal })
                    assertEquals(listOf(2, 4), apk.entriesWithSuffix(".so", "assets/").getOrThrow().map { it.ordinal })
                    assertEquals(listOf(1, 2, 3, 4), apk.entriesWithPrefix("assets/").getOrThrow().map { it.ordinal })
                    assertEquals(7, apk.entriesWithPrefix("子/").getOrThrow().single().ordinal)
                    assertEquals(7, apk.entriesWithSuffix("😀.so").getOrThrow().single().ordinal)
                    assertTrue(apk.entriesWithSuffix("an impossibly long suffix").getOrThrow().isEmpty())
                    assertEquals(7, apk.entriesWithSuffix("").getOrThrow().size)
                    assertEquals(8, apk.entries().getOrThrow().size)
                }
            }
        }
    }

    @Test fun prefixesRespectBoundsOwnershipAndNameLookup() = runTest {
        val bytes = ByteArray(131111) { it.toByte() }
        val fixture = ZipFixture(member("a", bytes), member("a", bytes.copyOf(5555), true), member("b", bytes))
        val apk = Apk.open(fixture.bytes)
        val first = apk.use {
            val entries = it.entries().getOrThrow()
            assertContentEquals(bytes.copyOf(131073), it.readEntryPrefix("b", 131073).getOrThrow())
            assertEquals(IssueKind.AMBIGUOUS, it.readEntryPrefix("a", 12).issues.single().kind)
            assertEquals(IssueKind.MISSING, it.readEntryPrefix("missing", 0).issues.single().kind)
            for (entry in entries.take(2)) {
                assertContentEquals(bytes.copyOf(12), it.readEntryPrefix(entry, 12).getOrThrow())
                assertTrue(it.readEntryPrefix(entry, 0).getOrThrow().isEmpty())
                assertEquals(IssueKind.MALFORMED, it.readEntryPrefix(entry, -1).issues.single().kind)
                assertEquals(IssueKind.MALFORMED, it.readEntryPrefix(entry, bytes.size + 1).issues.single().kind)
            }
            entries.first()
        }
        assertFailsWith<IllegalStateException> { apk.readEntryPrefix(first, 0) }
        Apk.open(fixture.bytes, ApkOptions(maxBufferBytes = 12)).use {
            assertEquals(IssueKind.MALFORMED, it.readEntryPrefix(first, 0).issues.single().kind)
            assertEquals(IssueKind.BUDGET, it.readEntryPrefix("b", 13).issues.single().kind)
            assertContentEquals(bytes.copyOf(12), it.readEntryPrefix("b", 12).getOrThrow())
        }
    }

    @Test fun prefixDoesNotCertifyTheTailOrBypassOutputCharges() = runTest {
        val bytes = ByteArray(60000) { 1 }
        val fixture = ZipFixture(member("a", bytes, true))
        Apk.open(fixture.bytes.patch(fixture.central - 1, 2, 1)).use {
            assertContentEquals(bytes.copyOf(12), it.readEntryPrefix("a", 12).getOrThrow())
            assertEquals(IssueKind.INTEGRITY, it.readEntry("a").issues.single().kind)
        }
        Apk.open(fixture.bytes, ApkOptions(outputBytes = 0)).use {
            assertEquals(IssueKind.BUDGET, it.readEntryPrefix("a", 12).issues.single().kind)
        }
    }

    @Test fun libraryScopesAndBatchOffsetsKeepOriginalRecords() = runTest {
        val data = byteArrayOf(55)
        val path = "lib/x86/libone.so"
        val fixture = ZipFixture(member(path, data), member("lib/x86/sub/libtwo.so", data),
            Member("lib/x86_64/lib64.so".encodeToByteArray(), flags = 8, wide = true, method = 8),
            member("assets/abi/hidden.so", data), member("other.so", data), member(path, data),
            member("lib/../bad.so", data), zip64 = true)
        for (selective in listOf(false, true)) {
            Apk.open(fixture.bytes, ApkOptions(selective = selective)).use { apk ->
                val standard = apk.nativeLibraryEntries().getOrThrow()
                assertEquals(listOf(0, 2, 5), standard.map { it.ordinal })
                assertEquals(listOf(0, 5), apk.nativeLibraryEntries(abi = "x86").getOrThrow().map { it.ordinal })
                assertEquals(3, apk.nativeLibraryEntries(NativeLibraryScope.ASSETS).getOrThrow().single().ordinal)
                assertEquals(7, apk.nativeLibraryEntries(NativeLibraryScope.ALL).getOrThrow().size)
                assertEquals(IssueKind.MALFORMED, apk.nativeLibraryEntries(abi = "x/86").issues.single().kind)
                assertTrue(apk.nativeLibraryEntries(NativeLibraryScope.ALL, "x86") is ParseResult.Failure)
                assertEquals(IssueKind.AMBIGUOUS, apk.nativeLibraryEntries(strictNames = true).issues.single().kind)
                assertEquals(2, apk.nativeLibraryEntries(abi = "x86_64", strictNames = true).getOrThrow().single().ordinal)
                val offsets = apk.dataOffsets(standard.reversed()).getOrThrow()
                assertEquals(standard.reversed(), offsets.keys.toList())
                assertEquals(3, offsets.values.toSet().size)
                for (entry in standard) assertEquals(apk.dataOffset(entry).getOrThrow(), offsets[entry])
                assertEquals(apk.nativeLibraries().getOrThrow().map { it.dataOffset }, standard.map { offsets[it] })
            }
        }
    }

    @Test fun strictNamesDetectIntroducedHiddenAndRetargetedLibraries() = runTest {
        val path = "lib/x86/libexample.so"
        for ((raw, decoded) in listOf(path to "notes", "notes" to path, path to "lib/arm64-v8a/new.so")) {
            Apk.open(ZipFixture(alias(raw, decoded)).bytes, ApkOptions(selective = true)).use {
                assertEquals(if (decoded.endsWith(".so")) 1 else 0, it.nativeLibraryEntries().getOrThrow().size)
                assertEquals(IssueKind.AMBIGUOUS, it.nativeLibraryEntries(strictNames = true).issues.single().kind)
            }
        }
        Apk.open(ZipFixture(alias(path, path), alias("a", "b")).bytes).use {
            assertEquals(path, it.nativeLibraryEntries(strictNames = true).getOrThrow().single().name)
        }
        Apk.open(ZipFixture(Member(byteArrayOf(-1))).bytes).use {
            assertEquals(IssueKind.MALFORMED, it.nativeLibraryEntries(strictNames = true).issues.single().kind)
        }
    }

    @Test fun entriesDoNotProbeHeadersAndBatchFailureIsAtomic() = runTest {
        val one = member("lib/arm/a.so", byteArrayOf(1))
        val fixture = ZipFixture(one, member("lib/arm/b.so", byteArrayOf(2)))
        val first = Apk.open(fixture.bytes).use { it.entries().getOrThrow().first() }
        val apk = Apk.open(fixture.bytes.patch(one.local().size, 0))
        apk.use {
            val records = it.nativeLibraryEntries().getOrThrow()
            assertEquals(2, records.size)
            assertTrue(it.dataOffsets(emptyList()).getOrThrow().isEmpty())
            assertTrue(it.dataOffsets(records) is ParseResult.Failure)
            assertTrue(it.dataOffsets(listOf(first)) is ParseResult.Failure)
            assertTrue(it.nativeLibraries().isPartial)
        }
        assertFailsWith<IllegalStateException> { apk.dataOffsets(emptyList()) }
    }

    @Test fun cancelledCompressedReadsReleaseTheReaderAndPropagate() = runTest {
        val bytes = ZipFixture(member("lib.so", elf64Fixture(), true)).bytes
        var cancel = false
        val source = object : RandomAccessSource {
            override val size = bytes.size.toLong()
            override suspend fun readAt(offset: Long, count: Int): ByteArray {
                if (cancel) throw CancellationException("cancel payload")
                return bytes.copyOfRange(offset.toInt(), offset.toInt() + count)
            }
        }
        Apk.borrow(source).use { apk ->
            val entry = apk.entries().getOrThrow().single()
            apk.dataOffset(entry).getOrThrow()
            cancel = true
            assertFailsWith<CancellationException> { apk.readEntryPrefix(entry, 4) }
            assertFailsWith<CancellationException> { apk.elfLayout(entry) }
            cancel = false
            assertEquals(64, apk.elfLayout(entry).getOrThrow().bits)
        }
    }
}
