package io.github.libchecker.kapk

import android.util.Log
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

private val refs = DexCodeQuery(references = setOf(DexReferenceKind.STRING, DexReferenceKind.METHOD))

private class Digest(private val exact: Boolean) {
    var checksum = 0L
    var count = 0
    val trace = mutableListOf<Int>()

    fun accept(method: Int, pc: Int, opcode: Int, index: Int, proto: Int): DexVisit {
        if (exact) {
            trace.add(method)
            trace.add(pc)
            trace.add(opcode)
            trace.add(index)
            trace.add(proto)
        }
        checksum = (((checksum * 31 + method) * 31 + pc) * 31 + opcode) * 31 + index + 37L * proto
        count++
        return DexVisit.CONTINUE
    }
}

private suspend fun DexView.walk(typed: Boolean, digest: Digest): DexTraversal {
    return if (typed) {
        visitInstructions(refs) {
            val ref = checkNotNull(it.operand)
            val proto = (ref as? DexOperand.MethodRef)?.callPrototypeIndex ?: -1
            digest.accept(it.caller.index, it.codeUnitOffset, it.opcode, ref.index, proto)
        }.getOrThrow()
    } else {
        visitReferenceIds(refs) { _, method, pc, opcode, _, index, proto ->
            digest.accept(method, pc, opcode, index, proto)
        }.getOrThrow()
    }
}

class InstructionComparison {
    @Test
    fun compare() = runBlocking<Unit> {
        val file = fixedInput()
        try {
            Apk.open(file.path).use { apk ->
                val files = apk.dexFiles().getOrThrow()
                val sample = files.maxBy { it.header.classes }
                val limits = DexLimits(maxRecords = 5_000_000, maxStringChars = 128 * 1024 * 1024)
                val input = apk.session.budget.inputLeft
                val output = apk.session.budget.outputLeft
                apk.openDex(sample.path, limits = limits).getOrThrow().use { dex ->
                    val first = Digest(true)
                    val second = Digest(true)
                    val full = dex.walk(true, first)
                    assertEquals(full, dex.walk(false, second))
                    assertEquals(first.trace, second.trace)
                    Log.i(DEX_TAG, "instructions entry=${sample.path} refs=${first.count} classes=${full.classes} " +
                        "methods=${full.methods} instructions=${full.instructions} input=${input - apk.session.budget.inputLeft} " +
                        "inflated=${output - apk.session.budget.outputLeft}")
                }
                // Each path starts with a fresh view over the same already decompressed bytes.
                val bytes = apk.readEntry(sample.path).getOrThrow()
                suspend fun read(typed: Boolean): Long {
                    val digest = Digest(false)
                    Dex.open(bytes, limits = limits).getOrThrow().use { dex ->
                        dex.walk(typed, digest)
                    }
                    return digest.checksum
                }
                DexMeasurements("instructions", iterations = 21, warmups = 5).compare(
                    "typed", "ids", { read(true) }, { read(false) },
                )
            }
        } finally {
            file.delete()
        }
    }
}
