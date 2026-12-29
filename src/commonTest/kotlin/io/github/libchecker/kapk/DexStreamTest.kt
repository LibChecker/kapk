package io.github.libchecker.kapk

import io.github.libchecker.kapk.binary.binaryInput
import io.github.libchecker.kapk.dex.DescriptorBlock
import io.github.libchecker.kapk.dex.DescriptorStream
import io.github.libchecker.kapk.zip.ZipFixture
import io.github.libchecker.kapk.zip.patch
import io.github.libchecker.kapk.zip.u32
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

class DexStreamTest {
    @Test
    fun descriptorOrdinalsAgreeWithFullIndexWhenMaterializationIsDisabled() = runTest {
        val dex = annotatedDex()
        val expected = Dex.read(dex).getOrThrow().classes!!
        val f = ZipFixture(member("classes.dex", dex), member("classes2.dex", dex, true))
        Apk.open(f.bytes, ApkOptions(maxBufferBytes = 0)).use { apk ->
            val seen = mutableMapOf<String, MutableMap<Int, String>>()
            val result = apk.visitDexClasses { file, index, name ->
                seen.getOrPut(file.path) { mutableMapOf() }[index] = name
                DexFileVisit.CONTINUE
            }.getOrThrow()
            assertEquals(DexClassesVisited(2, 2 * expected.size, false), result)
            assertEquals(2, seen.size)
            for (descriptors in seen.values) {
                assertEquals(expected, expected.indices.map { descriptors[it] })
            }
        }
    }

    @Test
    fun descriptorsCanSpanInflateChunksAndStopBeforeEndOfEntry() = runTest {
        val bytes = dexFixture()
        val prefix = 8189
        val sample = "Ltest/" + "ü".repeat(6000) + ";"
        val chars = sample.length
        // Append an MUTF-8 descriptor with a two-byte ULEB length across the first 8 KiB window.
        val extra = byteArrayOf(((chars and 127) or 128).toByte(), (chars ushr 7).toByte()) +
            sample.encodeToByteArray() + byteArrayOf(0)
        val padded = bytes.copyOf(prefix) + extra + ByteArray(36000)
        val dataStart = bytes.binaryInput().read(108, 4).readU32Le()
        u32(padded.size.toLong()).copyInto(padded, 32)
        u32(padded.size - dataStart).copyInto(padded, 104)
        u32(prefix.toLong()).copyInto(padded, 112 + 4 * 5)
        Apk.open(ZipFixture(member("classes.dex", padded, true)).bytes, ApkOptions(maxBufferBytes = 0)).use { apk ->
            val before = apk.session.budget.outputLeft
            val summary = apk.visitDexClasses { _, _, name ->
                assertEquals(sample, name)
                DexFileVisit.STOP
            }.getOrThrow()
            assertTrue(summary.stopped)
            assertTrue(before - apk.session.budget.outputLeft < padded.size)
        }
    }

    @Test
    fun storedClassPagesClipLongAndNonAsciiDescriptorsAndPreserveLimits() = runTest {
        val original = dexFixture()
        val start = original.binaryInput().read(108, 4).readU32Le()
        // The local header and name take 41 bytes. Split a string immediately after the ULEB header.
        for (sample in listOf("Ltest/正常;", "Ltest/" + "a".repeat(300) + ";", "Ltest/Plain;")) {
            val at = 65536 - 41 - 2
            val n = sample.length
            val length = if (n < 128) byteArrayOf(n.toByte()) else byteArrayOf((n or 128).toByte(), (n ushr 7).toByte())
            val data = original.copyOf(at) + length + sample.encodeToByteArray() + byteArrayOf(0)
            u32(data.size.toLong()).copyInto(data, 32)
            u32(data.size - start).copyInto(data, 104)
            u32(at.toLong()).copyInto(data, 112 + 4 * 5)
            for (bytes in listOf(data, data.patch(data.size - 1, 1, 1))) {
                Apk.open(ZipFixture(member("classes.dex", bytes)).bytes).use { apk ->
                    val result = apk.visitDexClasses { _, _, name ->
                        assertEquals(sample, name)
                        DexFileVisit.CONTINUE
                    }
                    if (bytes === data) {
                        assertEquals(1, result.getOrThrow().classes)
                        val tight = apk.visitDexClasses(limits = DexLimits(maxStringChars = n - 1)) { _, _, _ ->
                            error("Visited an over-budget descriptor")
                        }
                        assertEquals(IssueKind.BUDGET, tight.issues.single().kind)
                    } else {
                        assertEquals(IssueKind.MALFORMED, result.issues.single().kind)
                    }
                }
            }
        }
    }

    @Test
    fun invalidEntryKeepsLaterEvidenceAndBudgetFailureIsNotAbsence() = runTest {
        val dex = dexFixture()
        val broken = dex.patch(300, 0xffffffff)
        val bytes = ZipFixture(member("classes.dex", broken, true), member("classes2.dex", dex, true)).bytes
        Apk.open(bytes).use { apk ->
            val hits = mutableListOf<String>()
            val result = apk.visitDexClasses { file, _, _ ->
                hits.add(file.path)
                DexFileVisit.CONTINUE
            }
            assertEquals(listOf("classes2.dex"), hits)
            assertEquals(IssueKind.MALFORMED, assertIs<ParseResult.Partial<*>>(result).issues.single().kind)
            val capped = apk.visitDexClasses(maxTableBytes = 4) { _, _, _ -> error("Should not visit") }
            assertTrue(assertIs<ParseResult.Partial<*>>(capped).issues.all { it.kind == IssueKind.BUDGET })
            val error = IllegalArgumentException("caller")
            assertSame(error, assertFailsWith<IllegalArgumentException> {
                apk.visitDexClasses { _, _, _ -> throw error }
            })
            assertFailsWith<CancellationException> {
                apk.visitDexClasses { _, _, _ -> throw CancellationException("cancel") }
            }
        }
    }

    @Test
    fun aSplitDex041HeaderSurvivesReuseOfTheFirstBlock() = runTest {
        val header = ByteArray(120).patch(32, 120).patch(36, 120).patch(40, 0x12345678).patch(112, 120)
        "dex\n041\u0000".encodeToByteArray().copyInto(header)
        val workspace = ByteArray(112)
        var at = 0
        val reader = DescriptorStream(120, DexLimits(), 0) {
            val length = minOf(workspace.size, header.size - at)
            workspace.fill(-1)
            header.copyInto(workspace, 0, at, at + length)
            at += length
            DescriptorBlock(workspace, length)
        }
        assertTrue(reader.visit("classes.dex") { _, _, _ -> error("empty DEX") })
        assertEquals(header.size, at)
    }

    @Test
    fun aContainerUsesOneInflationForAllItsLogicalFiles() = runTest {
        fun header(at: Long): ByteArray {
            val h = ByteArray(120)
            "dex\n041\u0000".encodeToByteArray().copyInto(h)
            return h.patch(32, 120).patch(36, 120).patch(40, 0x12345678).patch(112, 240).patch(116, at)
        }
        val f = ZipFixture(member("classes.dex", header(0) + header(120), true))
        Apk.open(f.bytes, ApkOptions(outputBytes = 240)).use {
            val offsets = mutableListOf<Long>()
            val visited = it.visitDexFiles { file, _ ->
                offsets.add(file.header.headerOffset)
                DexFileVisit.CONTINUE
            }.getOrThrow()
            assertEquals(listOf(0L, 120L), offsets)
            assertEquals(DexFilesVisited(1, 2, false), visited)
            assertEquals(0L, it.session.budget.outputLeft)
        }
    }
}
