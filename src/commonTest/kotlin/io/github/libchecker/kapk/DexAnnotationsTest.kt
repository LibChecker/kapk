package io.github.libchecker.kapk

import io.github.libchecker.kapk.binary.binaryInput
import io.github.libchecker.kapk.dex.DexAccess
import io.github.libchecker.kapk.dex.DexCursor
import io.github.libchecker.kapk.dex.DexReader
import io.github.libchecker.kapk.dex.EncodedValues
import io.github.libchecker.kapk.io.BudgetExceeded
import io.github.libchecker.kapk.zip.ZipFixture
import io.github.libchecker.kapk.zip.patch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val OWNER = "Ldev/kapk/fixture/Annotated;"
private const val KOTLIN = "Lkotlin/Metadata;"
private val versionOnly = DexAnnotationQuery(types = setOf(KOTLIN), elements = setOf("mv"))

class DexAnnotationsTest {
    @Test
    fun classAnnotationsMatchTheCompilerAndDoNotDecodeUnrequestedStrings() = runTest {
        // The compiled d1 array references string 1. Its length is deliberately impossible.
        val original = annotatedDex()
        val indices = Dex.read(original, DexQuery(strings = true)).getOrThrow().strings!!
        val data = indices.indexOfFirst { it.startsWith('\u0000') }
        assertTrue(data >= 0)
        val input = original.binaryInput()
        val table = input.read(60, 4).readU32Le()
        val offset = input.read(table + data * 4L, 4).readU32Le().toInt()
        val broken = original.patch(offset, -1)
        for (bytes in listOf(original, broken)) {
            Dex.open(bytes).getOrThrow().use {
                val annotation = it.annotations(versionOnly).getOrThrow().single()
                assertEquals("Ldev/kapk/fixture/MetadataSample;", annotation.owner)
                assertEquals(DexVisibility.RUNTIME, annotation.visibility)
                assertEquals(setOf("mv"), annotation.elements.keys)
                val version = annotation.elements.getValue("mv") as DexValue.ArrayValue
                assertEquals(listOf(2, 3, 0), version.values.map { part -> (part as DexValue.IntValue).value })
            }
        }
        Dex.open(broken).getOrThrow().use { assertIs<ParseResult.Failure>(it.annotations()) }
    }

    @Test
    fun preservesSignedNumbersFloatingPointAndNestedAnnotations() = runTest {
        Dex.open(annotatedDex()).getOrThrow().use { view ->
            val annotation = view.annotations(DexAnnotationQuery(owners = setOf(OWNER))).getOrThrow().single()
            assertEquals("Ldev/kapk/fixture/Details;", annotation.type)
            val map = annotation.elements
            assertEquals(DexValue.ByteValue(-3), map["small"])
            assertEquals(DexValue.ShortValue(-32000), map["signed"])
            assertEquals(DexValue.CharValue('漢'), map["letter"])
            assertEquals(DexValue.LongValue(-9876543210L), map["wide"])
            assertEquals(DexValue.FloatValue(1.5f), map["ratio"])
            assertEquals(DexValue.DoubleValue(-9.125), map["real"])
            assertEquals(DexValue.BooleanValue(true), map["flag"])
            assertEquals(DexValue.Type("[Ljava/lang/String;"), map["type"])
            val nested = assertIs<DexValue.AnnotationValue>(map["nested"])
            assertEquals(DexValue.Text("nested"), nested.elements["value"])
            val choice = assertIs<DexValue.Reference>(map["choice"])
            assertEquals(DexReferenceKind.ENUM, choice.kind)
            assertEquals("TWO", view.fieldAt(choice.index).getOrThrow().name)
        }
    }

    @Test
    fun separatesFieldMethodAndParameterAnnotations() = runTest {
        val query = DexAnnotationQuery(DexAnnotationSite.entries.toSet(), setOf("Ldev/kapk/fixture/Marker;"))
        Dex.open(annotatedDex()).getOrThrow().use { view ->
            val list = view.annotations(query).getOrThrow()
            assertEquals(listOf("field", "method", "argument"), list.map { (it.elements["value"] as DexValue.Text).value })
            assertEquals(listOf(DexAnnotationSite.FIELD, DexAnnotationSite.METHOD, DexAnnotationSite.PARAMETER), list.map { it.site })
            assertEquals(0, list.last().parameterIndex)
            assertEquals("greet", view.methodAt(list.last().memberIndex!!).getOrThrow().name)
            assertEquals(list[1].memberIndex, list[2].memberIndex)
            assertEquals("field", view.fieldAt(list.first().memberIndex!!).getOrThrow().name)
        }
    }

    @Test
    fun selectiveStringSearchSkipsOversizedMarkersAndKeepsPoolBoundaries() = runTest {
        val bytes = annotatedDex()
        val strings = Dex.read(bytes, DexQuery(strings = true)).getOrThrow().strings!!
        Dex.open(bytes).getOrThrow().use { view ->
            val prefix = "~~R8"
            val all = strings.filter { it.startsWith(prefix) }
            assertEquals(3, all.size)
            assertEquals(all.drop(1), view.stringsWithPrefix(prefix, 48).getOrThrow())
            assertNull(view.stringAt(strings.indexOf(all.first()), 48).getOrThrow())
            assertEquals(0, view.findString(strings.first()).getOrThrow())
            assertEquals(strings.lastIndex, view.findString(strings.last()).getOrThrow())
            assertNull(view.findString(prefix).getOrThrow())
            assertTrue(view.stringsWithPrefix("missing").getOrThrow().isEmpty())
            assertEquals(strings, view.stringsWithPrefix("").getOrThrow())
            assertIs<ParseResult.Failure>(view.stringAt(strings.size))
        }
    }

    @Test
    fun annotationAndStringLimitsApplyToTheEntireView() = runTest {
        for (limits in listOf(DexLimits(maxValueDepth = 0), DexLimits(maxRecords = 2), DexLimits(maxStringChars = 3))) {
            Dex.open(annotatedDex(), limits = limits).getOrThrow().use { view ->
                val issue = assertIs<ParseResult.Failure>(view.annotations()).issue
                assertEquals(IssueKind.BUDGET, issue.kind)
            }
        }
        Dex.open(annotatedDex(), limits = DexLimits(maxStringLength = 48)).getOrThrow().use { view ->
            assertEquals(2, view.stringsWithPrefix("~~R8", 48).getOrThrow().size)
        }
    }

    @Test
    fun rejectsTruncatedDirectoriesAndInvalidEncodedValues() = runTest {
        val bytes = annotatedDex()
        val defs = bytes.binaryInput().read(100, 4).readU32Le().toInt()
        for (offset in listOf(1L, bytes.size - 4L, 0xffffffffL)) {
            Dex.open(bytes.patch(defs + 20, offset)).getOrThrow().use {
                assertIs<ParseResult.Failure>(it.annotations())
            }
        }
        suspend fun value(hex: String, limits: DexLimits = DexLimits()): DexValue? {
            val raw = bytes + hex.hexToByteArray()
            val dataStart = bytes.binaryInput().read(108, 4).readU32Le()
            val data = raw.patch(32, raw.size.toLong()).patch(104, raw.size - dataStart)
            val reader = DexReader(data.binaryInput(), data.size.toLong())
            val access = DexAccess(reader, reader.header(0), limits)
            return EncodedValues(access, DexCursor(access, bytes.size.toLong())).value()
        }
        assertEquals(DexValue.Null, value("1e"))
        assertEquals(DexValue.BooleanValue(false), value("1f"))
        assertEquals(DexValue.IntValue(-1), value("04ff"))
        val ints = "1c0404800400047f240001"
        assertEquals(
            DexValue.ArrayValue(listOf(-128, 0, 127, 256).map { DexValue.IntValue(it) }),
            value(ints, DexLimits(maxRecords = 9)),
        )
        assertFailsWith<BudgetExceeded> { value(ints, DexLimits(maxRecords = 8)) }
        assertFailsWith<BudgetExceeded> { value(ints, DexLimits(maxValueDepth = 0)) }
        assertFailsWith<IllegalArgumentException> { value("1c0204ff04") }
        assertEquals(DexValue.LongValue(Long.MIN_VALUE), value("e60000000000000080"))
        for (bad in listOf("3e", "5f", "1c80", "1cff7f", "01", "8400", "17ff", "1dff01", "e601")) {
            assertFailsWith<IllegalArgumentException>(bad) { value(bad) }
        }
    }

    @Test
    fun aSingleViewSharesDecompressionAndExpiresWithItsOwner() = runTest {
        val bytes = annotatedDex()
        val archive = Apk.open(ZipFixture(member("classes.dex", bytes, true)).bytes, ApkOptions(outputBytes = bytes.size.toLong()))
        val view = archive.openDex().getOrThrow()
        assertEquals(1, view.annotations(versionOnly).getOrThrow().size)
        assertEquals(3, view.stringsWithPrefix("~~R8").getOrThrow().size)
        assertEquals(0L, archive.session.budget.outputLeft)
        archive.close()
        assertFailsWith<IllegalStateException> { view.findString("x") }
        view.close()
        view.close()
        assertFailsWith<IllegalStateException> { view.annotations() }
    }
}
