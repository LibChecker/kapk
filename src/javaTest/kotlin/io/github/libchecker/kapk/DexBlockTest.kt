package io.github.libchecker.kapk

import io.github.libchecker.kapk.binary.binaryInput
import io.github.libchecker.kapk.zip.ZipFixture
import io.github.libchecker.kapk.zip.patch
import io.github.libchecker.kapk.zip.u32
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import kotlin.test.*

class DexBlockTest {
    private suspend fun padded(size: Int): ByteArray {
        val bytes = dexFixture().copyOf(size)
        val start = bytes.binaryInput().read(108, 4).readU32Le()
        u32(size.toLong()).copyInto(bytes, 32)
        u32(size - start).copyInto(bytes, 104)
        return bytes
    }

    @Test fun earlyStopDoesNotDrainButFullTraversalReportsBadCrcAndContinues() = runTest {
        val first = member("classes.dex", padded(48000), true)
        val f = ZipFixture(first, member("classes2.dex", dexFixture(), true))
        val corrupt = f.bytes.patch(first.local().lastIndex, 1, 1)
        Apk.open(corrupt, ApkOptions(outputBytes = 8192)).use { apk ->
            val result = apk.visitDexClasses { _, _, _ -> DexFileVisit.STOP }.getOrThrow()
            assertEquals(DexClassesVisited(1, 1, true), result)
            assertEquals(0L, apk.session.budget.outputLeft)
        }
        Apk.open(corrupt).use { apk ->
            val result = apk.visitDexClasses { _, _, _ -> DexFileVisit.CONTINUE }
            assertTrue(result.isPartial)
            assertEquals(IssueKind.INTEGRITY, result.issues.single().kind)
            assertEquals(DexClassesVisited(2, 2, false), result.valueOrNull())
        }
    }

    @Test fun truncatedDeflateAndTightOutputAreNeverComplete() = runTest {
        val entry = member("classes.dex", padded(24000), true)
        val f = ZipFixture(entry)
        // The stored DEFLATE block now promises a following block that is absent.
        val truncated = f.bytes.patch(entry.local().size - entry.body.size, 0, 1)
        Apk.open(truncated).use { apk ->
            val result = apk.visitDexClasses { _, _, _ -> DexFileVisit.CONTINUE }
            assertTrue(result.isPartial)
            assertEquals(IssueKind.MALFORMED, result.issues.single().kind)
            assertEquals(1, result.valueOrNull()?.classes)
        }
        Apk.open(f.bytes, ApkOptions(outputBytes = 23999)).use { apk ->
            val result = apk.visitDexClasses { _, _, _ -> DexFileVisit.CONTINUE }
            assertEquals(IssueKind.BUDGET, result.issues.single().kind)
            assertEquals(0L, apk.session.budget.outputLeft)
        }
    }

    @Test fun reusedBlocksAreClippedAndQueriesOwnTheirBuffers() = runTest {
        val dex = padded(160000)
        kotlin.random.Random(42).nextBytes(dex, 4096, dex.size)
        val expected = Dex.read(dex).getOrThrow().classes!!.single()
        val bytes = ByteArrayOutputStream().apply {
            ZipOutputStream(this).use { zip ->
                repeat(66) { i ->
                    zip.putNextEntry(ZipEntry(if (i == 0) "classes.dex" else "classes${i + 1}.dex"))
                    zip.write(if (i == 64) dex else dexFixture())
                    zip.closeEntry()
                }
            }
        }.toByteArray()
        val output = 65L * dexFixture().size + dex.size
        Apk.open(bytes, ApkOptions(maxBufferBytes = 0, outputBytes = 2 * output)).use { apk ->
            List(2) {
                async(kotlinx.coroutines.Dispatchers.Default) {
                    apk.visitDexClasses { _, ordinal, name ->
                        assertEquals(0, ordinal)
                        assertEquals(expected, name)
                        DexFileVisit.CONTINUE
                    }.getOrThrow()
                }
            }.awaitAll().forEach { assertEquals(DexClassesVisited(66, 66, false), it) }
            assertEquals(0L, apk.session.budget.outputLeft)
        }
    }
}
