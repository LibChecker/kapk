package io.github.libchecker.kapk

import io.github.libchecker.kapk.io.BufferedArchiveSource
import io.github.libchecker.kapk.zip.ZipFixture
import io.github.libchecker.kapk.zip.patch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ElfPrefixTest {
    @Test fun cancellationKeepsChargesAndReleasesTheInflater() = runTest {
        val raw = elf64Fixture()
        val moved = raw.copyOf(60000).patch(32, 8190, 8)
        raw.copyInto(moved, 8190, 64, 64 + raw[56] * 56)
        val zip = ZipFixture(member("library", moved, true)).bytes
        var reads = 0
        val source = object : BufferedArchiveSource {
            override val size = zip.size.toLong()
            override suspend fun readAt(offset: Long, count: Int) =
                zip.copyOfRange(offset.toInt(), offset.toInt() + count)

            override suspend fun readInto(offset: Long, destination: ByteArray, count: Int) {
                if (++reads == 2) throw CancellationException("second input block")
                zip.copyInto(destination, 0, offset.toInt(), offset.toInt() + count)
            }

            override suspend fun inflateTo(offset: Long, count: Long, emit: suspend (ByteArray) -> Unit) =
                error("Expected block inflater")

            override fun close() = Unit
        }
        Apk.openOwned(source, Apk.defaultOptions).use { apk ->
            val entry = apk.entries().getOrThrow().single()
            val budget = apk.session.budget
            val before = budget.inputLeft
            assertFailsWith<CancellationException> { apk.elfLayoutEvidence(entry) }
            assertEquals(before - entry.compressedSize, budget.inputLeft)
            assertTrue(budget.outputLeft < Apk.defaultOptions.outputBytes)
            assertEquals(Elf.layout(raw).getOrThrow(), apk.elfLayout(entry).getOrThrow())
        }
    }

    @Test fun prefixChargesActualBlocksAndNeverCertifiesTheTail() = runTest {
        val fixture = ZipFixture(member("lib", elf64Fixture().copyOf(60000), true))
        val corrupt = fixture.bytes.apply { this[fixture.central - 1] = 1 }
        Apk.open(corrupt, ApkOptions(outputBytes = 1024)).use { apk ->
            val entry = apk.entries().getOrThrow().single()
            assertTrue(apk.elfLayout(entry).isComplete)
            assertEquals(0L, apk.session.budget.outputLeft)
            assertEquals(IssueKind.BUDGET, apk.elfLayoutEvidence(entry).issues.single().kind)
        }
        Apk.open(corrupt).use { apk ->
            val entry = apk.entries().getOrThrow().single()
            assertTrue(apk.elfLayoutEvidence(entry).isComplete)
            assertEquals(IssueKind.INTEGRITY, apk.readEntry(entry).issues.single().kind)
        }
    }
}
