package io.github.libchecker.kapk

import io.github.libchecker.kapk.binary.binaryInput
import io.github.libchecker.kapk.zip.ZipFixture
import io.github.libchecker.kapk.zip.patch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlin.test.*

class SelectedDexTest {
    @Test fun selectByOrdinalWithoutChangingTheDefaultNameRules() = runTest {
        val first = dexFixture()
        val second = annotatedDex()
        val bytes = ZipFixture(
            member("assets/myclasses1.dex", first), member("assets/myclasses1.dex", second, true),
            member("classes01.dex", first), member("classes.dex", second),
        ).bytes
        Apk.open(bytes, ApkOptions(selective = true)).use { apk ->
            val entries = apk.findEntries { it.name?.endsWith(".dex") == true }.getOrThrow()
            assertEquals(4, entries.size)
            assertEquals("classes.dex", apk.dexFiles().getOrThrow().single().path)
            assertEquals(IssueKind.AMBIGUOUS, apk.entry("assets/myclasses1.dex").issues.single().kind)
            for ((i, entry) in entries.withIndex()) {
                val expected = Dex.read(if (i % 2 == 0) first else second).getOrThrow()
                val file = apk.dexFiles(entry).getOrThrow().single()
                assertEquals(entry.name, file.path)
                assertEquals(expected.header, file.header)
                val descriptors = mutableMapOf<Int, String>()
                apk.visitDexClasses(entry) { source, ordinal, name ->
                    assertEquals(file, source)
                    descriptors[ordinal] = name
                    DexFileVisit.CONTINUE
                }.getOrThrow()
                assertEquals(expected.classes, descriptors.indicesByOrdinal())
                var borrowed: DexView? = null
                val visited = apk.visitDexFiles(entry) { source, view ->
                    assertEquals(file, source)
                    borrowed = view
                    DexFileVisit.STOP
                }.getOrThrow()
                assertEquals(DexFilesVisited(1, 1, true), visited)
                assertFailsWith<IllegalStateException> { borrowed!!.stringAt(0) }
            }
            Apk.open(bytes).use { other ->
                assertEquals(IssueKind.MALFORMED, other.dexFiles(entries[0]).issues.single().kind)
                assertEquals(IssueKind.MALFORMED, other.visitDexFiles(entries[0]) { _, _ -> error("foreign") }.issues.single().kind)
                assertEquals(IssueKind.MALFORMED, other.visitDexClasses(entries[1]) { _, _, _ -> error("foreign") }.issues.single().kind)
            }
        }
    }

    private fun Map<Int, String>.indicesByOrdinal() = List(size) { getValue(it) }

    @Test fun explicitEntryPreservesBudgetAndCallbackContracts() = runTest {
        val dex = annotatedDex()
        val bytes = ZipFixture(member("code.bin", dex, true)).bytes
        val apk = Apk.open(bytes, ApkOptions(maxBufferBytes = 0))
        val entry = apk.entries().getOrThrow().single()
        val output = apk.session.budget.outputLeft
        assertEquals(IssueKind.BUDGET, apk.visitDexFiles(entry) { _, _ -> error("too large") }.issues.single().kind)
        assertEquals(output, apk.session.budget.outputLeft)
        assertFailsWith<CancellationException> {
            apk.visitDexClasses(entry) { _, _, _ -> throw CancellationException("stop") }
        }
        apk.close()
        assertFailsWith<IllegalStateException> { apk.dexFiles(entry) }
    }

    @Test fun resolveActualOperandsEvenIfAnIdIsDuplicated() = runTest {
        val bytes = annotatedDex()
        val marker = Dex.tryOpen(bytes).getOrThrow().use { it.findString("marker").getOrThrow()!! }
        val table = bytes.binaryInput().read(60, 4).readU32Le().toInt()
        val duplicate = bytes.patch(table, bytes.binaryInput().read(table + marker * 4L, 4).readU32Le())
        val pc = Dex.tryOpen(bytes).getOrThrow().use { it.body("invoke").code!!.offset.toInt() + 16 }
        val changed = duplicate.patch(pc + 2, 0, 2)
        val query = dexScanQuery { group("string") { className("dev.kapk.fixture.Calls"); string("marker") } }
        Dex.tryOpen(changed).getOrThrow().use { view ->
            val progress = mutableListOf<Int>()
            val scan = view.scan(query, resolveAtUse = true) { ordinal, total ->
                assertEquals(view.header.classes, total)
                progress += ordinal
            }.getOrThrow()
            val hit = scan.matches.getValue("string")
            assertEquals(0, hit.stringUse?.operandIndex)
            assertEquals((0..hit.classIndex).toList(), progress)
            assertFalse(scan.usedCallerIndex)
            val sentinel = IllegalArgumentException("caller")
            assertSame(sentinel, assertFailsWith<IllegalArgumentException> { view.scan(query) { _, _ -> throw sentinel } })
            assertFailsWith<CancellationException> { view.scan(query) { _, _ -> throw CancellationException("cancel") } }
        }
    }
}
