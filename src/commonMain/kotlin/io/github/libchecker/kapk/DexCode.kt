package io.github.libchecker.kapk

import io.github.libchecker.kapk.binary.checkedInt
import io.github.libchecker.kapk.dex.checkOperand
import io.github.libchecker.kapk.dex.CodeWalker
import io.github.libchecker.kapk.dex.DexAccess
import io.github.libchecker.kapk.dex.decodeInstructions
import io.github.libchecker.kapk.dex.resolveOperand

/** Physical file offset of a code_item. Instruction offsets and sizes use 16-bit units. */
data class DexCode(
    val offset: Long,
    val registers: Int,
    val incomingWords: Int,
    val outgoingWords: Int,
    val tries: Int,
    val debugInfoOffset: Long,
    val codeUnits: Int,
)

data class DexDeclaredMethod(
    val index: Int,
    val method: DexMethod,
    val accessFlags: Int,
    val direct: Boolean,
    val code: DexCode?,
)

sealed interface DexOperand {
    val index: Int

    data class StringRef(override val index: Int, val value: String) : DexOperand
    data class TypeRef(override val index: Int, val descriptor: String) : DexOperand
    data class FieldRef(override val index: Int, val field: DexField) : DexOperand
    data class MethodRef(
        override val index: Int,
        val method: DexMethod,
        val callPrototypeIndex: Int? = null,
    ) : DexOperand

    /** A call-site or handle ID is not evidence of a direct invocation. */
    data class Indexed(override val index: Int, val kind: DexReferenceKind) : DexOperand
}

data class DexInstruction(
    val caller: DexDeclaredMethod,
    val codeUnitOffset: Int,
    val opcode: Int,
    val width: Int,
    val operand: DexOperand?,
) {
    val fileOffset get() = checkNotNull(caller.code).offset + 16 + codeUnitOffset * 2L
    val isPayload get() = opcode > 0xff
}

enum class DexVisit { CONTINUE, SKIP_METHOD, SKIP_CLASS, STOP }

data class DexCodeQuery(
    val owners: Set<String>? = null,
    val methodIds: Set<Int>? = null,
    /** Null reports every instruction, including payloads, with decoded reference operands. */
    val references: Set<DexReferenceKind>? = null,
)

data class DexTraversal(val classes: Int, val methods: Int, val instructions: Int, val stopped: Boolean)

/** Enumerates definitions rather than all method IDs in the shared reference table. */
@Throws(Exception::class)
suspend fun DexView.declaredMethods(owners: Set<String>? = null): ParseResult<List<DexDeclaredMethod>> =
    codeResult { dex, walker ->
        val methods = mutableListOf<DexDeclaredMethod>()
        walker.walk({ owner, _, _ -> owners == null || dex.type(owner) in owners }) { method ->
            methods += method.resolve(dex)
            DexVisit.CONTINUE
        }
        methods
    }

/** Linear traversal of code items, without interpreting branches or executing any code. */
@Throws(Exception::class)
suspend fun DexView.visitInstructions(
    query: DexCodeQuery = DexCodeQuery(),
    visit: (DexInstruction) -> DexVisit,
): ParseResult<DexTraversal> = codeResult { dex, walker ->
    walker.walk({ owner, _, _ -> query.owners == null || dex.type(owner) in query.owners }) { method ->
        if (query.methodIds?.contains(method.index) == false) return@walk DexVisit.CONTINUE
        if (method.offset == 0L) {
            method.code(dex)
            return@walk DexVisit.CONTINUE
        }
        val caller = method.resolve(dex)
        decodeInstructions(dex, checkNotNull(caller.code)) { position, opcode, width, kind, id, proto ->
            walker.instructions++
            if (query.references != null && (kind == null || kind !in query.references)) {
                return@decodeInstructions DexVisit.CONTINUE
            }
            val operand = if (kind == null) null else walker.operand(caller.index, position) {
                dex.resolveOperand(kind, id, proto)
            } ?: return@decodeInstructions DexVisit.CONTINUE
            userCallback { visit(DexInstruction(caller, position, opcode, width, operand)) }
        }
    }
    walker.summary()
}

internal class UserCallbackFailure(val original: Exception) : Exception()

internal inline fun <T> userCallback(block: () -> T): T = try {
    block()
} catch (e: Exception) {
    throw UserCallbackFailure(e)
}

internal suspend inline fun <T> DexView.codeResult(block: (DexAccess, CodeWalker) -> T): ParseResult<T> {
    val dex = access()
    val issues = mutableListOf<ParseIssue>()
    val walker = CodeWalker(dex, issues)
    val result = try {
        block(dex, walker)
    } catch (failure: UserCallbackFailure) {
        throw failure.original
    }
    return if (issues.isEmpty()) ParseResult.Complete(result) else ParseResult.Partial(result, issues)
}

/** IDs belong to this logical DEX only. The optional prototype ID is -1 for ordinary invokes. */
fun interface DexReferenceVisitor {
    fun visit(
        classIndex: Int,
        methodIndex: Int,
        codeUnitOffset: Int,
        opcode: Int,
        kind: DexReferenceKind,
        index: Int,
        prototypeIndex: Int,
    ): DexVisit
}

@Throws(Exception::class)
suspend fun DexView.classDescriptorAt(index: Int): ParseResult<String> = parse {
    val dex = access()
    dex.type(dex.classDef(index).readU32Le().checkedInt())
}

/** Read only the requested reference IDs. No per-instruction model or decoded string is required. */
@Throws(Exception::class)
suspend fun DexView.visitReferenceIds(
    query: DexCodeQuery = DexCodeQuery(),
    visitor: DexReferenceVisitor,
): ParseResult<DexTraversal> = codeResult { dex, walker ->
    walker.walk({ owner, _, _ -> query.owners == null || dex.type(owner) in query.owners }) { method ->
        if (query.methodIds?.contains(method.index) == false) return@walk DexVisit.CONTINUE
        val code = method.code(dex) ?: return@walk DexVisit.CONTINUE
        method.checkOwner(dex)
        decodeInstructions(dex, code) { position, opcode, _, kind, id, proto ->
            walker.instructions++
            if (kind == null || query.references?.contains(kind) == false) return@decodeInstructions DexVisit.CONTINUE
            walker.operand(method.index, position) { dex.checkOperand(kind, id, proto) }
                ?: return@decodeInstructions DexVisit.CONTINUE
            userCallback { visitor.visit(method.classIndex, method.index, position, opcode, kind, id, proto) }
        }
    }
    walker.summary()
}
