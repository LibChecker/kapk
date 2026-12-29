package io.github.libchecker.kapk

import io.github.libchecker.kapk.binary.binaryInput
import io.github.libchecker.kapk.dex.DexAccess
import io.github.libchecker.kapk.dex.DexCursor
import io.github.libchecker.kapk.dex.DexReader
import io.github.libchecker.kapk.dex.EncodedValues
import io.github.libchecker.kapk.io.BinaryReader
import io.github.libchecker.kapk.zip.ZipFixture
import io.github.libchecker.kapk.zip.patch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runTest
import kotlin.test.*

class DexProjectionTest {
    private val mixed = dexScanQuery {
        group("calls") {
            classPrefix("dev.kapk.fixture.")
            string("marker")
            calls("dev.kapk.fixture.Calls", "used")
        }
        annotations("kotlin.Metadata") { elements("mv") }
        stringPrefix("~~R8")
    }

    private suspend fun compare(query: DexScanQuery, bytes: ByteArray = annotatedDex(), limits: DexLimits = DexLimits()) {
        val zip = ZipFixture(member("classes.dex", bytes)).bytes
        val paged = Apk.open(zip).use { apk ->
            apk.openDex(limits = limits).getOrThrow().use { it.scan(query) }
        }
        Dex.openOrThrow(bytes, limits = limits).use { assertEquals(paged, it.scan(query)) }
    }

    @Test fun mixedPrefixAndUnscopedAlternativesKeepIndependentClassEvidence() = runTest {
        val query = dexScanQuery {
            group("excluded") { classPrefix("absent."); string("marker") }
            group("exact") { className("dev.kapk.fixture.Calls") }
            group("any") { string("marker") }
            group("alternative") { classPrefix("absent."); calls("dev.kapk.fixture.Calls", "used") }
            group("alternative") { string("marker") }
        }
        compare(query)
        Dex.openOrThrow(annotatedDex()).use { view ->
            val result = view.scan(query).getOrThrow()
            assertEquals(setOf("exact", "any", "alternative"), result.matches.keys)
            assertEquals(1, result.matches.getValue("alternative").alternative)
        }
    }

    @Test fun projectedAndPagedScansAgreeOnMatchesAndMisses() = runTest {
        compare(mixed)
        compare(dexScanQuery {
            group("miss") { classPrefix("absent.") }
            annotations("missing.Annotation") { elements("mv") }
        })
        compare(dexScanQuery {
            group("all") { classPrefix("dev.kapk.") }
            annotations("dev.kapk.fixture.Details") { elements("nested") }
        })
        compare(dexScanQuery {
            group("a") { classPrefix("dev.") }
            group("b") { classPrefix("dev.kapk.") }
            annotations("kotlin.Metadata", "dev.kapk.fixture.Details") { elements("mv", "numbers") }
        })
        compare(dexScanQuery { annotations("kotlin.Metadata") { owners("dev.kapk.fixture.MetadataSample") } })
        compare(dexScanQuery { annotations("dev.kapk.fixture.Marker") { sites(DexAnnotationSite.FIELD) } })
    }

    @Test fun invalidOwnersAndUnrelatedCorruptDirectoriesAreStillReported() = runTest {
        val bytes = annotatedDex()
        val input = bytes.binaryInput()
        val classes = input.read(100, 4).readU32Le().toInt()
        val query = dexScanQuery {
            group("absent") { classPrefix("missing.") }
            annotations("missing.Type") { elements("ignored") }
        }
        for (bad in listOf(1L, bytes.size - 4L, 0xffffffffL)) compare(query, bytes.patch(classes + 20, bad))
        val owner = input.read(classes.toLong(), 4).readU32Le()
        val typeTable = input.read(68, 4).readU32Le()
        val stringId = input.read(typeTable + owner * 4L, 4).readU32Le()
        val stringTable = input.read(60, 4).readU32Le()
        val at = input.read(stringTable + stringId * 4L, 4).readU32Le().toInt()
        val length = bytes[at].toInt() and 127
        // Damage a suffix long after the prefix has already failed.
        val broken = bytes.patch(at + length, 0xff, 1)
        compare(query, broken)
        Dex.openOrThrow(broken).use { assertTrue(it.scan(query).isPartial) }
    }

    @Test fun skippedValuesStillEnforceStructureAndWorkLimits() = runTest {
        val bytes = annotatedDex()
        val dataStart = bytes.binaryInput().read(108, 4).readU32Le()
        suspend fun parseTail(hex: String, fast: Boolean, limits: DexLimits): Result<Any> = runCatching {
            val raw = bytes + "0100".hexToByteArray() + hex.hexToByteArray()
            val data = raw.patch(32, raw.size.toLong()).patch(104, raw.size - dataStart)
            val reader = DexReader(data.binaryInput(), data.size.toLong())
            val dex = DexAccess(reader, reader.header(0), limits)
            val cursor = DexCursor(dex, bytes.size.toLong())
            val skip = if (fast) BinaryReader(data) else null
            val value = EncodedValues(dex, cursor, skip).elements(0, emptySet(), true)
            value to cursor.position
        }
        for (hex in listOf("1c0204001f", "1d0001001e", "1c01", "5f", "1e", "1cff7f", "1dff01",
            "01", "8400", "1d0002001e001e", "e601", "3e", "1c80", "1c01" + "1c01".repeat(33) + "1e")) {
            for (limits in listOf(DexLimits(), DexLimits(maxRecords = 3), DexLimits(maxValueDepth = 0))) {
                val slow = parseTail(hex, false, limits)
                val fast = parseTail(hex, true, limits)
                assertEquals(slow.getOrNull(), fast.getOrNull(), hex)
                assertEquals(slow.exceptionOrNull()?.let { it::class }, fast.exceptionOrNull()?.let { it::class }, hex)
            }
        }
    }

    @Test fun residentReferenceCursorAgreesWithPagedTraversalThroughPayloadsAndBadOperands() = runTest {
        val bytes = annotatedDex()
        val query = dexScanQuery {
            group("all") { calls("missing.Api", "never") }
            group("string") { string("marker") }
            group("call") { calls("dev.kapk.fixture.Calls", "used") }
        }
        val (invoke, array) = Dex.openOrThrow(bytes).use {
            it.body("invoke").code!!.offset.toInt() + 16 to it.body("array").code!!.offset.toInt() + 16
        }
        for (input in listOf(
            bytes, bytes.patch(invoke + 2, 65535, 2), bytes.patch(invoke + 6, 65535, 2),
            bytes.patch(array, 0x73, 2), bytes.patch(array + 10, 0x7fffffff),
            bytes.patch(array + 18, 0x7fff, 2), bytes.patch(array + 20, -1),
            bytes.patch(array - 4, 1).patch(array, 0x18, 2),
            bytes.patch(array - 4, 1).patch(array, 0x100, 2),
            bytes.patch(array - 4, 2).patch(array, 0x300, 2),
        )) {
            compare(query, input)
        }
        compare(query, bytes, DexLimits(maxCodeUnits = 7))
    }

    @Test fun externalCancellationDuringInstructionTraversalStopsBeforeAnotherClass() = runTest {
        val query = dexScanQuery { group("absent") { calls("missing.Api", "never") } }
        val bytes = annotatedDex()
        suspend fun check(view: DexView) {
            var entered = false
            var visits = 0
            val failure = CancellationException("interrupted")
            val thrown = assertFailsWith<CancellationException> {
                view.scan(query, checkCancelled = {
                    if (entered) throw failure
                }) { _, _ ->
                    entered = true
                    visits++
                }
            }
            assertSame(failure, thrown)
            assertTrue(visits in 1..view.header.classes)
        }
        Dex.openOrThrow(bytes).use { check(it) }
        val zip = ZipFixture(member("classes.dex", bytes)).bytes
        Apk.open(zip).use { apk -> apk.openDex().getOrThrow().use { check(it) } }
    }

    @Test fun scanLimitsAndCancellationRemainEnforced() = runTest {
        for (limits in listOf(
            DexLimits(maxStringChars = 3), DexLimits(maxRecords = 2), DexLimits(maxValueDepth = 0),
            DexLimits(maxStringLength = 12), DexLimits(maxCodeUnits = 1),
        )) compare(mixed, limits = limits)
        val job = async {
            Dex.openOrThrow(annotatedDex()).use {
                cancel()
                it.scan(mixed)
            }
        }
        assertFailsWith<CancellationException> { job.await() }
    }

    @Test fun deferredNamesRemainReadableAfterPrefixAndAnnotationMisses() = runTest {
        val bytes = annotatedDex()
        val expected = Dex.read(bytes, DexQuery(strings = true)).getOrThrow().strings!!
        val miss = dexScanQuery {
            group("none") { classPrefix("no.match.") }
            annotations("absent.Type") { elements("ignored") }
        }
        Dex.openOrThrow(bytes).use { view ->
            val scan = view.scan(miss).getOrThrow()
            assertTrue(scan.matches.isEmpty() && scan.annotations.isEmpty())
            for ((index, name) in expected.withIndex()) {
                assertEquals(index, view.findString(name).getOrThrow())
                assertEquals(name, view.stringAt(index).getOrThrow())
            }
            assertEquals(view.annotations(mixed.annotations!!).getOrThrow(), view.scan(mixed).getOrThrow().annotations)
        }
    }

    @Test fun budgetsAreSharedAcrossClassProjectionAndSelectedValues() = runTest {
        val bytes = annotatedDex()
        val query = dexScanQuery {
            annotations("kotlin.Metadata") { elements("mv") }
            group("known") { classPrefix("dev.kapk.fixture.") }
        }
        for (n in listOf(0, 4, 64, 128, 255, 512, 1024, 8192)) {
            compare(query, bytes, DexLimits(maxStringChars = n))
            compare(query, bytes, DexLimits(maxRecords = n))
        }
    }
}
