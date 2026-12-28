package io.github.libchecker.kapk

import io.github.libchecker.kapk.zip.patch
import io.github.libchecker.kapk.zip.u16
import io.github.libchecker.kapk.zip.u32
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

private const val CALLS = "Ldev/kapk/fixture/Calls;"
private val stringsAndCalls = setOf(DexReferenceKind.STRING, DexReferenceKind.METHOD)

internal suspend fun DexView.body(name: String) =
    declaredMethods(setOf(CALLS)).getOrThrow().single { it.method.name == name }

class DexCodeTest {
    @Test
    fun comparesAllCallsAndStringReferencesAgainstDexdumpAndTheIdVisitor() = runTest {
        Dex.open(annotatedDex()).getOrThrow().use { view ->
            val query = DexCodeQuery(references = stringsAndCalls)
            val typed = mutableListOf<String>()
            val methods = view.declaredMethods().getOrThrow().associateBy { it.index }
            val full = view.visitInstructions(query) {
                val kind = when (it.operand) {
                    is DexOperand.StringRef -> "STRING"
                    is DexOperand.MethodRef -> "METHOD"
                    else -> error("Unexpected operand")
                }
                typed += "${it.fileOffset}:${it.codeUnitOffset}:$kind:${it.operand.index}"
                DexVisit.CONTINUE
            }.getOrThrow()
            assertEquals(disassembledReferences, typed)
            val ids = mutableListOf<String>()
            val owners = mutableMapOf<Int, String>()
            val fast = view.visitReferenceIds(query) { classId, method, pc, _, kind, id, _ ->
                val caller = methods.getValue(method)
                val previous = owners.put(classId, caller.method.owner)
                assertTrue(previous == null || previous == caller.method.owner)
                ids += "${caller.code!!.offset + 16 + pc * 2}:$pc:$kind:$id"
                DexVisit.CONTINUE
            }.getOrThrow()
            assertEquals(typed, ids)
            assertEquals(full, fast)
            for ((i, name) in owners) assertEquals(name, view.classDescriptorAt(i).getOrThrow())
        }
    }

    @Test
    fun methodTableIsNotAnInvocationAndPayloadWordsAreNotOperands() = runTest {
        Dex.open(annotatedDex()).getOrThrow().use { view ->
            val bodies = view.declaredMethods(setOf(CALLS)).getOrThrow()
            assertEquals(2, bodies.count { it.method.name == "used" })
            assertNull(bodies.single { it.method.name == "noCode" }.code)
            assertTrue(bodies.any { it.direct } && bodies.any { !it.direct })
            val instructions = mutableListOf<DexInstruction>()
            view.visitInstructions(DexCodeQuery(owners = setOf(CALLS))) {
                instructions += it
                DexVisit.CONTINUE
            }.getOrThrow()
            val calls = instructions.mapNotNull { (it.operand as? DexOperand.MethodRef)?.method }
            assertEquals(listOf("Ljava/lang/String;"), calls.single { it.name == "used" }.parameters)
            assertEquals(setOf(0x100, 0x200, 0x300), instructions.filter { it.isPayload }.map { it.opcode }.toSet())
            assertTrue(instructions.filter { it.isPayload }.all { it.operand == null })
            assertEquals(22, instructions.single { it.opcode == 0x300 }.width)
            assertTrue(instructions.any { it.operand is DexOperand.FieldRef })
            assertTrue(instructions.any { it.operand is DexOperand.TypeRef })
            for ((method, items) in instructions.groupBy { it.caller }) {
                assertEquals(method.code!!.codeUnits, items.sumOf { it.width })
            }
        }
    }

    @Test
    fun supportsJumboRangeAndVersionedInvokePolymorphic() = runTest {
        val original = annotatedDex()
        val body = Dex.open(original).getOrThrow().use { it.body("invoke") }
        val start = body.code!!.offset.toInt() + 16
        val method = original[start + 6].toInt() and 255
        val string = original[start + 2].toInt() and 255
        val rewritten = original.copyOf()
        (u16(0x1b) + u32(string.toLong()) + u16(0x177) + u16(method) + u16(0)).copyInto(rewritten, start)
        val query = DexCodeQuery(methodIds = setOf(body.index), references = stringsAndCalls)
        Dex.open(rewritten).getOrThrow().use { view ->
            val hits = mutableListOf<DexInstruction>()
            view.visitInstructions(query) { hits += it; DexVisit.CONTINUE }.getOrThrow()
            assertEquals(listOf(0x1b, 0x77), hits.map { it.opcode })
            assertEquals("marker", (hits.first().operand as DexOperand.StringRef).value)
            assertEquals("used", (hits.last().operand as DexOperand.MethodRef).method.name)
        }
        val poly = original.copyOf()
        (u16(0xfb) + u16(method) + u16(0) + u16(1)).copyInto(poly, start)
        Dex.open(poly).getOrThrow().use { view ->
            view.visitInstructions(query) {
                assertEquals(1, (it.operand as DexOperand.MethodRef).callPrototypeIndex)
                DexVisit.STOP
            }.getOrThrow().also { assertTrue(it.stopped) }
        }
        Dex.open(poly.patch(6, '5'.code.toLong(), 1)).getOrThrow().use { view ->
            assertIs<ParseResult.Partial<*>>(view.visitInstructions(query) { DexVisit.CONTINUE })
        }
    }

    @Test
    fun retainsEarlyHitsAndContinuesAtKnownBoundaries() = runTest {
        val original = annotatedDex()
        val body = Dex.open(original).getOrThrow().use { it.body("invoke") }
        val start = body.code!!.offset.toInt() + 16
        val bad = original.patch(start + 6, 0xffff, 2)
        val selected = DexCodeQuery(methodIds = setOf(body.index), references = stringsAndCalls)
        Dex.open(bad).getOrThrow().use { view ->
            val events = mutableListOf<DexReferenceKind>()
            val result = view.visitReferenceIds(selected) { _, _, _, _, kind, _, _ ->
                events += kind
                DexVisit.CONTINUE
            }
            assertEquals(listOf(DexReferenceKind.STRING), events)
            assertEquals(IssueKind.MALFORMED, assertIs<ParseResult.Partial<DexTraversal>>(result).issues.single().kind)
            val early = view.visitInstructions(selected) { DexVisit.STOP }.getOrThrow()
            assertTrue(early.stopped)
            val strings = selected.copy(references = setOf(DexReferenceKind.STRING))
            assertFalse(view.visitInstructions(strings) { DexVisit.CONTINUE }.getOrThrow().stopped)
        }
        Dex.open(original.patch(start + 2, 0xffff, 2)).getOrThrow().use { view ->
            val later = mutableListOf<Int>()
            assertIs<ParseResult.Partial<*>>(view.visitInstructions(selected) {
                later += it.opcode
                DexVisit.CONTINUE
            })
            assertEquals(listOf(0x71), later)
        }
    }

    @Test
    fun detectsOverflowTruncationAndBadPayloadTargets() = runTest {
        val original = annotatedDex()
        val body = Dex.open(original).getOrThrow().use { it.body("array") }
        val start = body.code!!.offset.toInt() + 16
        for (bad in listOf(
            original.patch(start - 4, -1),
            original.patch(start, 0x73, 2),
            original.patch(start - 4, 1).patch(start, 0x18, 2),
            original.patch(start + 10, 0x7fffffff),
            original.patch(start + 18, 0x7fff, 2),
            original.patch(start + 20, -1),
        )) {
            Dex.open(bad).getOrThrow().use { view ->
                val result = view.visitInstructions(DexCodeQuery(methodIds = setOf(body.index))) { DexVisit.CONTINUE }
                assertIs<ParseResult.Partial<*>>(result)
            }
        }
    }

    @Test
    fun budgetsCancellationAndCallbackExceptionsDoNotTurnIntoAbsence() = runTest {
        Dex.open(annotatedDex(), limits = DexLimits(maxCodeUnits = 1)).getOrThrow().use { view ->
            val result = view.visitInstructions { DexVisit.CONTINUE }
            assertEquals(IssueKind.BUDGET, assertIs<ParseResult.Partial<DexTraversal>>(result).issues.single().kind)
        }
        Dex.open(annotatedDex()).getOrThrow().use { view ->
            val failure = IllegalArgumentException("caller")
            assertSame(failure, assertFailsWith<IllegalArgumentException> {
                view.visitInstructions { throw failure }
            })
            assertFailsWith<CancellationException> {
                view.visitReferenceIds { _, _, _, _, _, _, _ -> throw CancellationException("stop") }
            }
            val classes = mutableSetOf<Int>()
            view.visitReferenceIds { cls, _, _, _, _, _, _ ->
                assertTrue(classes.add(cls))
                DexVisit.SKIP_CLASS
            }.getOrThrow()
            assertTrue(classes.size > 1)
        }
    }
}
