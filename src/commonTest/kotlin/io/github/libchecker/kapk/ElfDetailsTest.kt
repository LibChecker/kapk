package io.github.libchecker.kapk

import io.github.libchecker.kapk.zip.ZipFixture
import io.github.libchecker.kapk.zip.patch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlin.test.*

class ElfDetailsTest {
    // Two tables share the same strings. The first includes weak and undefined functions.
    private fun sample(wide: Boolean = false, little: Boolean = true): ByteArray {
        val data = ByteArray(640)
        fun put(at: Int, value: Int, width: Int = 4) {
            repeat(width) {
                data[at + if (little) it else width - 1 - it] = (value.toLong() ushr (8 * it)).toByte()
            }
        }
        "7f454c46".hexToByteArray().copyInto(data)
        data[4] = if (wide) 2 else 1
        data[5] = if (little) 1 else 2
        data[6] = 1
        put(16, 3, 2)
        put(20, 1)
        val h = if (wide) 64 else 52
        val s = if (wide) 64 else 40
        val w = if (wide) 8 else 4
        val step = if (wide) 24 else 16
        put(if (wide) 40 else 32, 64, w)
        put(h - 12, h, 2)
        put(h - 6, s, 2)
        put(h - 4, 4, 2)
        for (i in 1..3) {
            val at = 64 + i * s
            put(at + 4, when (i) { 1 -> 11; 2 -> 3; else -> 2 })
            val off = at + 8 + 2 * w
            put(off, if (i == 2) 500 else 320, w)
            put(off + w, if (i == 2) 8 else step * 4, w)
            if (i != 2) {
                put(off + 2 * w, 2)
                put(at + s - w, step, w)
            }
        }
        "\u0000JNI_ok\u0000".encodeToByteArray().copyInto(data, 500)
        repeat(4) {
            val at = 320 + it * step
            put(at, 1)
            val info = at + if (wide) 4 else 12
            data[info] = if (it == 1) 0x22 else 0x12
            if (it != 2) put(info + 2, 1, 2)
        }
        return data
    }

    @Test fun endianWidthOrderAndTableSelection() = runTest {
        for (wide in listOf(false, true)) for (little in listOf(false, true)) {
            val bytes = sample(wide, little)
            val seen = mutableListOf<ElfSymbol>()
            val visitor = object : ElfSymbolVisitor {
                override fun table(table: ElfSymbolTable) =
                    if (table.index == 1) ElfTableAction.VISIT else ElfTableAction.SKIP
                override fun symbol(symbol: ElfSymbol) = seen.add(symbol)
            }
            val full = Elf.visitSymbols(bytes, visitor = visitor).getOrThrow()
            assertEquals(ElfSymbolSummary(true, true, true), full)
            assertEquals(listOf("JNI_ok", "JNI_ok"), seen.filter { it.defined && it.binding == 1 && it.type == 2 }.map { it.name })
            assertEquals(listOf(1, 2, 1, 1), seen.map { it.binding })
            assertEquals(ElfSymbolSummary(true, null, false), Elf.visitSymbols(bytes) { false }.getOrThrow())
            val zip = ZipFixture(member("文.so", bytes), member("文.so", bytes, true))
            Apk.open(zip.bytes, ApkOptions(maxBufferBytes = bytes.size)).use { apk ->
                val expected = seen.toList()
                for (entry in apk.entries().getOrThrow()) {
                    seen.clear()
                    assertEquals(full, apk.visitElfSymbols(entry, visitor = visitor).getOrThrow())
                    assertEquals(expected, seen)
                }
            }
        }
    }

    @Test fun rejectsDamagedTablesAndStopsOnLimits() = runTest {
        val bytes = sample()
        for (bad in listOf(bytes.patch(140, 0), bytes.patch(128, 3), bytes.patch(124, 63),
            bytes.patch(320, 8), bytes.patch(507, 1, 1), bytes.copyOf(160))) {
            assertEquals(IssueKind.MALFORMED, Elf.visitSymbols(bad) { true }.issues.single().kind)
            assertTrue(Elf.layout(bad).isComplete)
        }
        for (limits in listOf(ElfSymbolLimits(1), ElfSymbolLimits(maxNameBytes = 3))) {
            assertEquals(IssueKind.BUDGET, Elf.visitSymbols(bytes, limits) { true }.issues.single().kind)
        }
        assertFailsWith<CancellationException> { Elf.visitSymbols(bytes) { throw CancellationException("cancel") } }
        val failure = IllegalArgumentException("client")
        assertSame(failure, assertFails { Elf.visitSymbols(bytes) { throw failure } })
        val none = bytes.patch(32, 0).patch(48, 0, 2)
        assertFalse(Elf.visitSymbols(none) { true }.getOrThrow().hasSections)
        assertTrue(Elf.needed(none).getOrThrow().isEmpty())
    }

    @Test fun independentQueriesAndScopeLifetime() = runTest {
        val bytes = elf64Fixture().patch(0x238 + 4, 999999)
        lateinit var borrowed: ElfDetails
        Elf.withDetails(bytes) {
            borrowed = it
            assertEquals(listOf("libdl.so", "libc.so"), it.needed().getOrThrow().map { b -> b.decodeToString() })
            it.visitSymbols { true }
        }.getOrThrow()
        assertFailsWith<IllegalStateException> { borrowed.needed() }
        val bad = bytes.patch(56, 500, 2)
        assertIs<ParseResult.Failure>(Elf.layout(bad))
        val short = sample().patch(28, 52).patch(42, 32, 2).patch(44, 2, 2)
            .patch(52, 1).patch(80, 4096).copyOf(90)
        val recovery = Elf.recoverLayout(short)
        assertTrue(recovery.isPartial)
        assertEquals(4096L, recovery.valueOrNull()!!.minLoadAlignment)
        assertIs<ParseResult.Failure>(Elf.recoverLayout(short.copyOf(70)))
        Apk.open(ZipFixture(member("x", short, true)).bytes, ApkOptions(maxBufferBytes = 60)).use {
            assertEquals(IssueKind.BUDGET, it.recoverElfLayout(it.entries().getOrThrow().single()).issues.single().kind)
        }
    }

    @Test fun dynamicNamesPreserveOrderBytesAndMappingBounds() = runTest {
        val bytes = elf64Fixture()
        val first = (0x2f0 until 0x324).first { bytes.decodeToString(it, it + 8) == "libdl.so" }
        val nonAscii = bytes.patch(first, 255, 1)
        assertEquals(255, Elf.needed(nonAscii).getOrThrow().first()[0].toInt() and 255)
        assertIs<ParseResult.Failure>(Elf.read(nonAscii))
        val duplicate = bytes.copyOf()
        bytes.copyInto(duplicate, 0x400, 0x3f0, 0x400)
        assertEquals(listOf("libdl.so", "libdl.so"), Elf.needed(duplicate).getOrThrow().map { it.decodeToString() })
        for (bad in listOf(bytes.patch(0x4a0, 9, 8), bytes.patch(0x500, 9, 8),
            bytes.patch(0x4a8, 0x39c, 8), bytes.patch(0x3f8, 52, 8))) {
            assertEquals(IssueKind.MALFORMED, Elf.needed(bad).issues.single().kind)
        }
        val extended = bytes.patch(56, 65535, 2).patch(40, 1024, 8).patch(1024 + 44, 9)
        assertEquals(2, Elf.needed(extended).getOrThrow().size)
        val invalidLoad = bytes.patch(120 + 48, 17, 8)
        assertEquals(2, assertIs<ParseResult.Partial<ElfLayout>>(Elf.recoverLayout(invalidLoad)).value.loads.size)
    }

    @Test fun extendedSectionCountAndLongNamesAreBounded() = runTest {
        val bytes = sample().patch(48, 0, 2).patch(84, 4)
        assertTrue(Elf.visitSymbols(bytes) { true }.getOrThrow().hasStaticTable == true)
        val long = bytes.copyOf(71000).patch(164, 70000)
        long.fill(65, 501, 70499)
        assertEquals(IssueKind.BUDGET, Elf.visitSymbols(long) { true }.issues.single().kind)
        val skip = object : ElfSymbolVisitor {
            override fun table(table: ElfSymbolTable) = ElfTableAction.SKIP
            override fun symbol(symbol: ElfSymbol): Boolean = error("Skipped table")
        }
        assertEquals(true, Elf.visitSymbols(long, skip).getOrThrow().hasStaticTable)
    }

    @Test fun prefixesPreserveOrderDuplicatesAndStrictValidation() = runTest {
        val names = "\u0000JNI_ok\u0000other\u0000Java_文\u0000".encodeToByteArray()
        val bytes = sample().patch(164, names.size.toLong()).patch(336, 8).patch(352, 14)
        names.copyInto(bytes, 500)
        val all = mutableListOf<ElfSymbol>()
        val summary = Elf.visitSymbols(bytes) { all.add(it) }.getOrThrow()
        val seen = mutableListOf<ElfSymbol>()
        fun select(vararg keys: String) = object : ElfSymbolVisitor {
            override fun namePrefixes() = keys.toList()
            override fun symbol(symbol: ElfSymbol) = seen.add(symbol)
        }
        for (keys in listOf(listOf("JNI_", "Java_", "J"), listOf("Java_文"), listOf("JNI_okX"),
            listOf(""), emptyList())) {
            seen.clear()
            assertEquals(summary, Elf.visitSymbols(bytes, select(*keys.toTypedArray())).getOrThrow())
            assertEquals(all.filter { symbol -> keys.isEmpty() || keys.any { symbol.name.startsWith(it) } }, seen)
        }
        val reject = select("never")
        seen.clear()
        for (bad in listOf(bytes.patch(510, 255, 1), bytes.patch(164, 12), bytes.patch(336, 9999),
            bytes.patch(350, 7, 2))) {
            assertEquals(IssueKind.MALFORMED, Elf.visitSymbols(bad, reject).issues.single().kind)
        }
        for (limits in listOf(ElfSymbolLimits(maxSymbols = 1), ElfSymbolLimits(maxNameBytes = 12))) {
            assertEquals(IssueKind.BUDGET, Elf.visitSymbols(bytes, limits, reject).issues.single().kind)
        }
        assertTrue(seen.isEmpty())
        val failure = IllegalArgumentException("prefix callback")
        assertSame(failure, assertFails {
            Elf.visitSymbols(bytes, object : ElfSymbolVisitor {
                override fun namePrefixes(): List<String> = throw failure
                override fun symbol(symbol: ElfSymbol) = true
            })
        })
    }

    @Test fun pageCrossingNamesUseTheCompleteValidatedString() = runTest {
        val name = "a".repeat(5000) + "文"
        val encoded = ("\u0000" + name + "\u0000").encodeToByteArray()
        val bytes = sample().copyOf(73000).patch(160, 65500).patch(164, encoded.size.toLong())
        encoded.copyInto(bytes, 65500)
        val zip = ZipFixture(member("x", bytes))
        val seen = mutableListOf<String>()
        val visitor = object : ElfSymbolVisitor {
            override fun namePrefixes() = listOf("aa")
            override fun symbol(symbol: ElfSymbol) = seen.add(symbol.name)
        }
        Apk.open(zip.bytes).use {
            it.visitElfSymbols(it.entries().getOrThrow().single(), visitor).getOrThrow()
            assertEquals(List(8) { name }, seen)
        }
        val bad = bytes.patch(65500 + encoded.size - 2, 255, 1)
        val mismatch = object : ElfSymbolVisitor {
            override fun namePrefixes() = listOf("x")
            override fun symbol(symbol: ElfSymbol): Boolean = error("Unexpected match")
        }
        assertEquals(IssueKind.MALFORMED, Elf.visitSymbols(bad, mismatch).issues.single().kind)
    }

    @Test fun declarationsNeverBecomeValidatedLoads() = runTest {
        val raw = sample().patch(28, 52).patch(42, 32, 2).patch(44, 2, 2)
            .patch(52, 1).patch(68, 999).patch(72, 999).patch(80, 65536).copyOf(90)
        val bad = raw.patch(20, 9).patch(40, 0, 2)
        for (bytes in listOf(raw, bad)) {
            val expected = ElfLayoutEvidence(3, if (bytes === raw) 65536L else null, null)
            Elf.withDetails(bytes) {
                val result = it.layoutEvidence()
                assertEquals(expected, assertIs<ParseResult.Partial<ElfLayoutEvidence>>(result).value)
                assertEquals(2, result.issues.size)
                assertNull(result.getOrNull())
                assertIs<ParseResult.Failure>(it.layout())
                assertIs<ParseResult.Failure>(it.recoverLayout())
                it.layoutEvidence()
            }
            Apk.open(ZipFixture(member("a", bytes, true)).bytes).use {
                val entry = it.entries().getOrThrow().single()
                assertEquals(expected, it.elfLayoutEvidence(entry).valueOrNull())
                assertIs<ParseResult.Failure>(it.elfLayout(entry))
            }
        }
        for (invalid in listOf(raw.patch(0, 0), raw.patch(5, 0, 1), raw.copyOf(50))) {
            assertIs<ParseResult.Failure>(Elf.withDetails(invalid) { it.layoutEvidence() })
        }
    }

    @Test fun missingStringSizeUsesOnlyOneFileBackedMapping() = runTest {
        val missing = elf64Fixture().patch(0x4b0, 9, 8)
        suspend fun recover(bytes: ByteArray) = Elf.withDetails(bytes) { it.recoverNeeded() }
        assertIs<ParseResult.Failure>(Elf.needed(missing))
        val result = recover(missing)
        assertTrue(result.isPartial && result.issues.single().message.contains("DT_STRSZ"))
        assertEquals(listOf("libdl.so", "libc.so"), result.valueOrNull()!!.map { it.decodeToString() })
        val overlap = missing.copyOf()
        missing.copyInto(overlap, 176, 120, 176)
        for (bad in listOf(overlap, missing.patch(0x4a8, 0x39c, 8), missing.patch(0x3f8, 0xac, 8),
            missing.patch(0x500, 9, 8), elf64Fixture().patch(0x4b8, 2, 8))) {
            assertIs<ParseResult.Failure>(recover(bad))
        }
    }

    @Test fun invalidSymbolIndexIsEvidenceOnlyAndNeverFollowed() = runTest {
        val bytes = sample().patch(334, 4, 2).patch(382, 7, 2)
        assertIs<ParseResult.Failure>(Elf.visitSymbols(bytes) { true })
        val seen = mutableListOf<ElfSymbol>()
        val visitor = object : ElfSymbolVisitor {
            override fun namePrefixes() = listOf("JNI_")
            override fun table(table: ElfSymbolTable) =
                if (table.index == 1) ElfTableAction.VISIT else ElfTableAction.SKIP
            override fun symbol(symbol: ElfSymbol) = seen.add(symbol)
        }
        val result = Elf.withDetails(bytes) { it.recoverSymbols(visitor = visitor) }
        assertTrue(result.isPartial && result.issues.single().message.contains("index 4"))
        assertEquals(ElfSymbolSummary(true, true, true), result.valueOrNull())
        assertEquals(listOf("JNI_ok", "JNI_ok"), seen.filter { it.defined && it.binding == 1 }.map { it.name })
        assertFailsWith<CancellationException> {
            Elf.withDetails(bytes) { it.recoverSymbols { throw CancellationException("cancel") } }
        }
        val limited = Elf.withDetails(bytes) { it.recoverSymbols(ElfSymbolLimits(1)) { true } }
        assertEquals(IssueKind.BUDGET, limited.issues.single().kind)
        for (bad in listOf(bytes.patch(320, 8), bytes.patch(128, 4), bytes.patch(507, 1, 1))) {
            assertIs<ParseResult.Failure>(Elf.withDetails(bad) { it.recoverSymbols { true } })
        }
    }
}
