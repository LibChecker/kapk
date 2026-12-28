package io.github.libchecker.kapk

import io.github.libchecker.kapk.zip.Member
import io.github.libchecker.kapk.zip.ZipFixture
import io.github.libchecker.kapk.zip.u16
import io.github.libchecker.kapk.zip.u32
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

class SelectiveEntriesTest {
    private val selective = ApkOptions(selective = true)

    private fun alias(path: String, payload: ByteArray): Member {
        val name = path.encodeToByteArray()
        val extra = u16(0x7075) + u16(5 + name.size) + byteArrayOf(1) + u32(0x3610a686) + name
        return Member("hello".encodeToByteArray(), wide = true, extra = extra, payload = payload)
    }

    @Test fun rawPrefixesKeepAliasesAndNeverReplaceTheCompleteIndex() = runTest {
        val dex = dexFixture()
        val f = ZipFixture(
            member("assets/unrelated", byteArrayOf()), alias("classes10.dex", dex),
            member("classes01.dex", dex), member("classes1.dex", dex), member("classes.dex", dex),
            alias("lib/x86/liba.so", byteArrayOf(1)), alias("META-INF/A.rSa", byteArrayOf(2)),
            member("assets/classes2.dex", dex), member("classes2.dex.bak", dex), zip64 = true,
        )
        Apk.open(f.bytes, selective).use { apk ->
            val paths = listOf("classes10.dex", "classes.dex")
            suspend fun checkQueries() {
                assertEquals(paths, apk.dexFiles().getOrThrow().map { it.path })
                assertEquals(paths, apk.dexEntries(DexEntryScope.ROOT).map { it.name })
                assertEquals(listOf("liba.so"), apk.nativeLibraries().getOrThrow().map { it.name })
                assertEquals(setOf(SignatureScheme.V1), apk.signingInfo().getOrThrow().detectedSchemes)
                assertEquals("assets/classes2.dex", apk.dexEntries(DexEntryScope.INCLUDING_NESTED).last().name)
                assertEquals(9, apk.findEntries { true }.getOrThrow().size)
            }
            checkQueries()
            val all = apk.entries().getOrThrow()
            assertEquals(9, all.size)
            checkQueries()
            assertSame(all, apk.entries().getOrThrow())
        }
    }

    @Test fun duplicatesAndInvalidSkippedRecordsStillFailBeforeCallbacks() = runTest {
        val dex = member("classes.dex", dexFixture())
        val duplicate = ZipFixture(dex, alias("classes.dex", dexFixture()))
        Apk.open(duplicate.bytes, selective).use { apk ->
            val result = apk.visitDexClasses { _, _, _ -> error("ambiguous DEX") }
            assertEquals(IssueKind.AMBIGUOUS, result.issues.single().kind)
        }
        val broken = Member("assets/skip".encodeToByteArray(), extra = u16(1) + u16(8))
        Apk.open(ZipFixture(dex, broken).bytes, selective).use { apk ->
            assertEquals(IssueKind.MALFORMED, apk.dexFiles().issues.single().kind)
            assertEquals(IssueKind.MALFORMED, apk.signingInfo().issues.single().kind)
            assertEquals(IssueKind.MALFORMED, apk.nativeLibraries().issues.single().kind)
        }
        val unrelated = member("assets/other", byteArrayOf())
        Apk.open(ZipFixture(dex, unrelated).bytes, selective.copy(maxNameBytes = 11)).use { apk ->
            assertEquals(IssueKind.BUDGET, apk.dexFiles().issues.single().kind)
        }
    }
}
