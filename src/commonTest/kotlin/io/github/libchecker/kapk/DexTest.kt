package io.github.libchecker.kapk

import io.github.libchecker.kapk.zip.ZipFixture
import io.github.libchecker.kapk.zip.patch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DexTest {
    @Test
    fun matchesD8AndDexdump() = runTest {
        val bytes = dexFixture()
        val index = Dex.read(bytes, DexQuery(types = true, methods = true, fields = true, strings = true)).getOrThrow()
        assertEquals(DexHeader(38, 0, bytes.size.toLong(), 15, 6, 4, 1, 6, 1), index.header)
        val owner = "Ldev/kapk/fixture/Example;"
        assertEquals(listOf(owner), index.classes)
        assertEquals(6, index.types?.size)
        assertEquals(DexField(owner, "VALUE", "I"), index.fields?.single())
        val string = "Ljava/lang/String;"
        assertEquals(DexMethod(owner, "greet", listOf(string), string), index.methods!!.single { it.name == "greet" })
        assertTrue("Hello, " in index.strings!!)
        assertNull(Dex.read(bytes).getOrThrow().methods)
    }

    @Test
    fun handlesMultidexInBothStorageModesAndKeepsPartialCounts() = runTest {
        val f = ZipFixture(
            member("classes.dex", dexFixture(), true), member("classes2.dex", dexFixture()),
            member("classes3.dex", ByteArray(3)), member("assets/classes.dex", dexFixture()),
            member("classes01.dex", dexFixture()),
        )
        Apk.open(f.bytes, ApkOptions(maxBufferBytes = 32)).use {
            val result = assertIs<ParseResult.Partial<List<DexFile>>>(it.dexFiles())
            assertEquals(listOf("classes.dex", "classes2.dex"), result.value.map { file -> file.path })
            assertEquals(2, result.value.sumOf { file -> file.header.classes })
            assertEquals(1, result.issues.size)
            assertEquals(IssueKind.BUDGET, assertIs<ParseResult.Failure>(it.dexIndex()).issue.kind)
            assertEquals(1, it.dexIndex("classes2.dex").getOrThrow().classes!!.size)
        }
    }

    @Test
    fun walksContainerHeadersAndRejectsIncorrectContainerOffsets() = runTest {
        fun header(at: Long): ByteArray {
            val bytes = ByteArray(120)
            "dex\n041\u0000".encodeToByteArray().copyInto(bytes)
            return bytes.patch(32, 120).patch(36, 120).patch(40, 0x12345678)
                .patch(112, 240).patch(116, at)
        }
        val data = header(0) + header(120)
        val f = ZipFixture(member("classes.dex", data, true))
        Apk.open(f.bytes).use {
            assertEquals(listOf(0L, 120L), it.dexFiles().getOrThrow().map { dex -> dex.header.headerOffset })
            assertEquals(41, it.dexIndex(headerOffset = 120).getOrThrow().header.version)
        }
        assertIs<ParseResult.Failure>(Dex.read(data.patch(236, 1), headerOffset = 120))
    }

    @Test
    fun validatesOffsetsAndBudgetsBeforeIndexAllocation() = runTest {
        val bytes = dexFixture()
        for (bad in listOf(
            bytes.patch(32, 0), bytes.patch(60, -1), bytes.patch(96, 0x10000000),
            bytes.patch(300, 1000), bytes.patch(445, 0xffffffff, 4), bytes.copyOf(111),
        )) assertIs<ParseResult.Failure>(Dex.read(bad))
        for (query in listOf(DexQuery(maxRecords = 0), DexQuery(maxStringChars = 1))) {
            assertEquals(IssueKind.BUDGET, assertIs<ParseResult.Failure>(Dex.read(bytes, query)).issue.kind)
        }
    }

    @Test
    fun modifiedUtf8PreservesNulAndSurrogatePairs() = runTest {
        val bytes = dexFixture()
        // Replace the string at index 1 with a two-byte NUL and two UTF-16 surrogate units.
        val sample = "03c080eda0bdedb88000".hexToByteArray()
        sample.copyInto(bytes, 575)
        val updated = bytes.patch(112 + 4, 575)
        assertEquals("\u0000😀", Dex.read(updated, DexQuery(strings = true)).getOrThrow().strings!![1])
    }
}
