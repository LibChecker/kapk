package io.github.libchecker.kapk.dex

import io.github.libchecker.kapk.DexOperand
import io.github.libchecker.kapk.DexReferenceKind
import io.github.libchecker.kapk.DexVisit
import io.github.libchecker.kapk.binary.MemoryInput
import io.github.libchecker.kapk.binary.checkedInt
import io.github.libchecker.kapk.io.BinaryReader
import io.github.libchecker.kapk.userCallback
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

// Standard DEX instruction formats, in 16-bit code units. Zero marks reserved opcodes.
private val widths = IntArray(256) { opcode ->
    when (opcode) {
        0, 1, 4, 7, in 0x0a..0x12, 0x1d, 0x1e, 0x21, 0x27, 0x28, in 0x7b..0x8f, in 0xb0..0xcf -> 1
        2, 5, 8, 0x13, 0x15, 0x16, 0x19, 0x1a, 0x1c, 0x1f, 0x20, 0x22, 0x23, 0x29,
        in 0x2d..0x3d, in 0x44..0x6d, in 0x90..0xaf, in 0xd0..0xe2, 0xfe, 0xff -> 2
        3, 6, 9, 0x14, 0x17, 0x1b, in 0x24..0x26, in 0x2a..0x2c,
        in 0x6e..0x72, in 0x74..0x78, 0xfc, 0xfd -> 3
        0xfa, 0xfb -> 4
        0x18 -> 5
        else -> 0
    }
}

private val references = Array(256) { opcode ->
    when (opcode) {
        0x1a, 0x1b -> DexReferenceKind.STRING
        0x1c, 0x1f, 0x20, 0x22, in 0x23..0x25 -> DexReferenceKind.TYPE
        in 0x52..0x6d -> DexReferenceKind.FIELD
        in 0x6e..0x72, in 0x74..0x78, 0xfa, 0xfb -> DexReferenceKind.METHOD
        0xfc, 0xfd -> DexReferenceKind.CALL_SITE
        0xfe -> DexReferenceKind.METHOD_HANDLE
        0xff -> DexReferenceKind.PROTOTYPE
        else -> null
    }
}

// The fast path uses exactly the same width table. Payloads, payload references,
// version-dependent opcodes and reserved formats always go through advance().
private val fixedWidths = widths.copyOf().apply {
    this[0] = 0
    this[0x26] = 0
    this[0x2b] = 0
    this[0x2c] = 0
    fill(0, 0xfa)
}

private fun payloadWidth(opcode: Int, at: Int, input: BinaryReader): Int {
    require(at % 2 == 0) { "Unaligned DEX payload" }
    val count = input.readU16Le()
    return when (opcode) {
        0x0100 -> 4 + 2 * count
        0x0200 -> 2 + 4 * count
        0x0300 -> {
            require(count == 1 || count == 2 || count == 4 || count == 8) { "Invalid array element width" }
            (4L + (input.readU32Le() * count + 1) / 2).checkedInt()
        }
        else -> throw IllegalArgumentException("Invalid DEX payload $opcode")
    }
}

private fun payloadTarget(code: EncodedMethod, at: Int, relative: Int): Int {
    val target = at.toLong() + relative
    require(target in 0 until code.units.toLong() && target % 2 == 0L)
    return target.toInt()
}

private fun payloadKind(opcode: Int) = when (opcode) {
    0x26 -> 0x0300
    0x2b -> 0x0100
    else -> 0x0200
}

private fun checkedWidth(version: Int, opcode: Int, at: Int, remaining: Int, data: BinaryReader): Int {
    if (opcode in 0xfa..0xff && version < (if (opcode >= 0xfe) 39 else 38)) {
        throw IllegalArgumentException("Invalid opcode $opcode for DEX $version")
    }
    val width = if (opcode > 255) {
        require(remaining >= if (opcode == 0x0300) 4 else 2) { "Truncated DEX payload header" }
        payloadWidth(opcode, at, data)
    } else widths[opcode]
    require(width in 1..remaining) { "Unknown or truncated DEX instruction at $at" }
    return width
}

/**
 * A resident cursor is reused for the walk. Instruction widths and payload targets stay
 * bounded by the current code item. A paged window may cover only a subset of that item.
 */
internal class InstructionCursor(private val dex: DexAccess) {
    private val input = dex.file.input
    private val resident = (input as? MemoryInput)?.cursor()
    private var window: BinaryReader? = resident
    // Code unit at the start of the window. The resident window begins before the method.
    private var firstUnit = 0
    private var base = 0L
    private var until = 0
    private var offset = 0
    private var width = 0
    var opcode = 0
        private set
    var id = 0
        private set
    var proto = -1
        private set

    val position get() = offset - width
    val kind get() = references[opcode and 255]
    val units get() = width

    fun reset(code: EncodedMethod) {
        base = code.offset + 16
        offset = 0
        width = 0
        until = if (resident == null) 0 else code.units
        if (resident != null) firstUnit = -(base.checkedInt() / 2)
    }

    /** Ten bytes cover every fixed instruction and all payload headers. */
    suspend fun fill(code: EncodedMethod) {
        val n = minOf(8192, code.units - offset)
        window = input.read(base + offset * 2L, n * 2)
        firstUnit = offset
        until = offset + n
    }

    fun hasWindow(code: EncodedMethod) = until - offset >= minOf(5, code.units - offset)

    fun more(code: EncodedMethod) = offset < code.units

    /** Return the absolute payload location only if the target requires another window. */
    fun advance(code: EncodedMethod): Long {
        val bytes = checkNotNull(window)
        val at = offset
        bytes.seek((at - firstUnit) * 2)
        val first = bytes.readU16Le()
        val op = first and 255
        opcode = if (op == 0) first else op
        width = checkedWidth(dex.header.version, opcode, at, code.units - at, bytes)
        dex.chargeCodeUnits(width)
        offset += width
        id = when {
            references[op] == null -> -1
            op == 0x1b -> bytes.readU32Le().toInt()
            else -> bytes.readU16Le()
        }
        proto = if (op == 0xfa || op == 0xfb) {
            bytes.skip(2)
            bytes.readU16Le()
        } else -1
        if (op == 0x26 || op == 0x2b || op == 0x2c) {
            val target = payloadTarget(code, at, bytes.readU32Le().toInt())
            if (target < firstUnit || target >= until) return base + 2L * target
            bytes.seek((target - firstUnit) * 2)
            require(bytes.readU16Le() == payloadKind(op)) { "Invalid DEX payload target" }
        }
        return -1L
    }

    /** Skip non-candidate instructions in the current window, retaining the full validation cost. */
    fun nextReference(
        code: EncodedMethod,
        walker: CodeWalker,
        context: CoroutineContext,
        cancel: (() -> Unit)?,
        strings: Boolean,
        methods: Boolean,
        stringIds: IntArray?,
        methodIds: IntArray?,
    ): Long {
        val data = checkNotNull(window)
        while (more(code) && hasWindow(code)) {
            if (walker.instructions and 63 == 0) {
                context.ensureActive()
                if (cancel != null) userCallback { cancel() }
            }
            val at = (offset - firstUnit) * 2
            val op = data.byteAt(at)
            val step = fixedWidths[op]
            if (step != 0) {
                require(step <= code.units - offset) { "Unknown or truncated DEX instruction at $offset" }
                dex.chargeCodeUnits(step)
                offset += step
                walker.instructions++
                val reference = references[op]
                if (strings && reference == DexReferenceKind.STRING || methods && reference == DexReferenceKind.METHOD) {
                    data.seek(at + 2)
                    val index = if (op == 0x1b) data.readU32Le().toInt() else data.readU16Le()
                    val string = reference == DexReferenceKind.STRING
                    val ids = if (string) stringIds else methodIds
                    val count = if (string) dex.header.strings else dex.header.methods
                    // Out-of-range operands must reach the ordinary issue handler even on a miss.
                    if (ids != null && index in 0 until count && !ids.containsId(index)) continue
                    id = index
                    opcode = op
                    width = step
                    proto = -1
                    return -1L
                }
                continue
            }
            val target = advance(code)
            if (target >= 0L) return target
            walker.instructions++
            if (strings && kind == DexReferenceKind.STRING || methods && kind == DexReferenceKind.METHOD) return -1L
        }
        return -2L
    }

    suspend fun checkTarget(at: Long) {
        require(input.read(at, 2).readU16Le() == payloadKind(opcode)) { "Invalid DEX payload target" }
    }
}

internal suspend inline fun decodeInstructions(
    dex: DexAccess,
    code: EncodedMethod,
    visit: (position: Int, opcode: Int, width: Int, kind: DexReferenceKind?, id: Int, proto: Int) -> DexVisit,
): DexVisit {
    val context = currentCoroutineContext()
    val cursor = InstructionCursor(dex)
    cursor.reset(code)
    var seen = 0
    while (cursor.more(code)) {
        if (seen++ % 64 == 0) context.ensureActive()
        if (!cursor.hasWindow(code)) cursor.fill(code)
        val target = cursor.advance(code)
        if (target >= 0) cursor.checkTarget(target)
        val action = visit(cursor.position, cursor.opcode, cursor.units, cursor.kind, cursor.id, cursor.proto)
        if (action != DexVisit.CONTINUE) return action
    }
    return DexVisit.CONTINUE
}

internal suspend inline fun DexAccess.checkOperand(kind: DexReferenceKind, id: Int, proto: Int) {
    val count = when (kind) {
        DexReferenceKind.STRING -> header.strings
        DexReferenceKind.TYPE -> header.types
        DexReferenceKind.FIELD, DexReferenceKind.ENUM -> header.fields
        DexReferenceKind.METHOD -> header.methods
        DexReferenceKind.CALL_SITE -> mapCount(7, 4)
        DexReferenceKind.METHOD_HANDLE -> mapCount(8, 8)
        DexReferenceKind.PROTOTYPE -> header.prototypes
    }
    require(id in 0 until count) { "Invalid $kind operand $id" }
    if (proto >= 0) file.protos.at(proto)
}

internal suspend fun DexAccess.resolveOperand(kind: DexReferenceKind, id: Int, proto: Int): DexOperand {
    checkOperand(kind, id, proto)
    return when (kind) {
        DexReferenceKind.STRING -> DexOperand.StringRef(id, text(id))
        DexReferenceKind.TYPE -> DexOperand.TypeRef(id, type(id))
        DexReferenceKind.FIELD -> DexOperand.FieldRef(id, field(id))
        DexReferenceKind.METHOD -> DexOperand.MethodRef(id, method(id), proto.takeIf { it >= 0 })
        else -> DexOperand.Indexed(id, kind)
    }
}
