package io.github.libchecker.kapk

import io.github.libchecker.kapk.io.BinaryReader
import io.github.libchecker.kapk.zip.ZipFixture
import io.github.libchecker.kapk.zip.patch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlin.test.*

class DexLightProjectionTest {
    private val tag = "Lkotlin/Metadata;"
    private suspend fun compare(view: DexView) {
        val query = DexAnnotationQuery(types = setOf(tag), elements = setOf("mv"))
        val expected = view.annotations(query).getOrThrow().associate {
            it.owner to (it.elements.getValue("mv") as DexValue.ArrayValue).values.map { v -> (v as DexValue.IntValue).value }
        }
        assertEquals(1, expected.size)
        val observed = mutableMapOf<String, List<Int>>()
        val order = mutableListOf<Int>()
        view.visitClassIntArrays(tag, "mv", { i, n ->
            order += i
            assertEquals(view.header.classes, n)
        }) { owner, values ->
            observed[owner] = values.toList()
            values.fill(-1)
        }.getOrThrow()
        assertEquals(expected, observed)
        assertEquals((0 until view.header.classes).toList(), order)
        view.visitClassIntArrays(tag, "mv") { owner, values -> assertEquals(expected[owner], values.toList()) }.getOrThrow()
        view.visitClassIntArrays(tag, "absent") { _, _ -> error("missing element") }.getOrThrow()
        view.visitClassIntArrays(tag, "k") { _, _ -> error("not an array") }.getOrThrow()
        val failure = IllegalArgumentException("client")
        assertSame(failure, assertFailsWith<IllegalArgumentException> {
            view.visitClassIntArrays(tag, "mv") { _, _ -> throw failure }
        })
    }

    @Test fun typedAndLightProjectionsAgreeForResidentAndPagedData() = runTest {
        val bytes = annotatedDex()
        Dex.openOrThrow(bytes).use { compare(it) }
        for (compressed in listOf(false, true)) {
            Apk.open(ZipFixture(member("classes.dex", bytes, compressed)).bytes).use { apk ->
                apk.openDex().getOrThrow().use { compare(it) }
            }
        }
    }

    @Test fun projectionEnforcesRecordBudgetsAndCancellation() = runTest {
        val bytes = annotatedDex()
        val stop = DexLimits(maxRecords = 0)
        Dex.openOrThrow(bytes, limits = stop).use { view ->
            assertEquals(IssueKind.BUDGET, view.visitClassIntArrays(tag, "mv") { _, _ -> error("budget") }.issues.first().kind)
        }
        Dex.openOrThrow(bytes).use { view ->
            assertFailsWith<CancellationException> {
                view.visitClassIntArrays(tag, "mv", { _, _ -> throw CancellationException() }) { _, _ -> }
            }
        }
    }

    @Test fun aliasedElementNamesAndEmptyDirectoriesAgreeAcrossInputs() = runTest {
        val original = annotatedDex()
        val reader = BinaryReader(original)
        val strings = Dex.read(original, DexQuery(strings = true)).getOrThrow().strings!!
        val table = reader.u32At(60).toInt()
        val mv = strings.indexOf("mv")
        val xi = strings.indexOf("xi")
        assertTrue(mv >= 0 && xi > mv)
        val aliased = original.patch(table + 4 * xi, reader.u32At(table + 4 * mv))
        val second = reader.u32At(100).toInt() + 32
        assertEquals(0L, reader.u32At(second + 20))
        val badOwner = original.patch(second, -1)
        val query = DexAnnotationQuery(types = setOf(tag), elements = setOf("mv"))
        suspend fun verify(view: DexView, malformed: Boolean) {
            val full = view.annotations(query)
            val light = view.visitClassIntArrays(tag, "mv") { _, _ -> error("no array expected") }
            if (malformed) {
                assertEquals(IssueKind.MALFORMED, full.issues.first().kind)
                assertEquals(IssueKind.MALFORMED, light.issues.first().kind)
            } else {
                assertEquals(DexValue.IntValue(48), full.getOrThrow().single().elements["mv"])
                light.getOrThrow()
            }
        }
        for (data in listOf(aliased, badOwner)) {
            Dex.openOrThrow(data).use { verify(it, data === badOwner) }
            Apk.open(ZipFixture(member("classes.dex", data, false)).bytes).use { apk ->
                apk.openDex().getOrThrow().use { verify(it, data === badOwner) }
            }
        }
    }

    @Test fun arraysRetainOnlyDirectIntegersAndValidateOtherValues() = runTest {
        val original = annotatedDex()
        val encoded = byteArrayOf(0x1c, 3, 4, 2, 4, 3, 4, 0)
        val offset = (0..original.size - encoded.size).single { start ->
            encoded.indices.all { original[start + it] == encoded[it] }
        }

        suspend fun check(data: ByteArray, expected: List<Int>?, limits: DexLimits = DexLimits()) {
            suspend fun verify(view: DexView) {
                val events = mutableListOf<List<Int>>()
                val result = view.visitClassIntArrays(tag, "mv") { _, values -> events.add(values.toList()) }
                if (expected == null) {
                    assertFalse(result.isComplete)
                    assertTrue(events.isEmpty())
                } else {
                    result.getOrThrow()
                    assertEquals(listOf(expected), events)
                }
            }
            Dex.openOrThrow(data, limits = limits).use { verify(it) }
            Apk.open(ZipFixture(member("classes.dex", data, false)).bytes).use { apk ->
                apk.openDex(limits = limits).getOrThrow().use { verify(it) }
            }
        }

        // Three one-byte VALUE_INTs, a mixed array, then two signed two-byte ints.
        check(original.patch(offset + 3, 0xff, 1), listOf(-1, 3, 0))
        check(original.patch(offset + 4, 0x17, 1), listOf(2, 0))
        check(original.copyOf().also {
            byteArrayOf(0x1c, 2, 0x24, 1, -1, 0x24, -1, 0).copyInto(it, offset)
        }, listOf(-255, 255))
        check(original.copyOf().also {
            byteArrayOf(0x1c, 2, 0x1c, 1, 4, 5, 4, 1).copyInto(it, offset)
        }, listOf(1))
        for (kind in 0x15..0x1b) check(original.patch(offset + 4, (0xff00 + kind).toLong(), 2), null)
        check(original.patch(offset + 2, 0x84, 1), null)
        check(original.patch(offset + 1, 0x7fffffff), null)
        check(original, null, DexLimits(maxValueDepth = 0))

        // A missing method handle precedes a nested array which would exhaust the depth limit.
        val broken = original.copyOf().also {
            byteArrayOf(0x1c, 2, 0x16, -1, 0x1c, 1, 4, 1).copyInto(it, offset)
        }
        val limits = DexLimits(maxValueDepth = 1)
        suspend fun verifyFirstError(view: DexView) {
            val result = view.visitClassIntArrays(tag, "mv") { _, _ -> error("broken handle") }
            assertEquals(IssueKind.MALFORMED, result.issues.first().kind)
        }
        Dex.openOrThrow(broken, limits = limits).use { verifyFirstError(it) }
        Apk.open(ZipFixture(member("classes.dex", broken, false)).bytes).use { apk ->
            apk.openDex(limits = limits).getOrThrow().use { verifyFirstError(it) }
        }
    }
}
