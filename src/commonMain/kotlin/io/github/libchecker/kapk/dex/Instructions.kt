package io.github.libchecker.kapk.dex

import io.github.libchecker.kapk.DexCode
import io.github.libchecker.kapk.DexOperand
import io.github.libchecker.kapk.DexReferenceKind
import io.github.libchecker.kapk.DexVisit
import io.github.libchecker.kapk.binary.checkedInt
import io.github.libchecker.kapk.io.BinaryReader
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

private suspend fun checkPayload(dex: DexAccess, code: DexCode, opcode: Int, at: Int, relative: Int) {
    val target = at.toLong() + relative
    require(target in 0 until code.codeUnits.toLong() && target % 2 == 0L)
    val expected = when (opcode) {
        0x26 -> 0x0300
        0x2b -> 0x0100
        else -> 0x0200
    }
    val offset = code.offset + 16 + target * 2
    require(dex.file.input.read(offset, 2).readU16Le() == expected) { "Invalid DEX payload target" }
}

/** Keep ordinary instruction reads synchronous. A payload may be much larger than the window. */
internal suspend inline fun decodeInstructions(
    dex: DexAccess,
    code: DexCode,
    visit: (position: Int, opcode: Int, width: Int, kind: DexReferenceKind?, id: Int, proto: Int) -> DexVisit,
): DexVisit {
    val context = currentCoroutineContext()
    var at = 0
    var until = 0
    var window = BinaryReader(byteArrayOf())
    var seen = 0
    while (at < code.codeUnits) {
        if (seen++ % 64 == 0) context.ensureActive()
        val remaining = code.codeUnits - at
        // Ten bytes cover every fixed instruction and all payload headers.
        if (until - at < minOf(5, remaining)) {
            val units = minOf(remaining, 8192)
            window = dex.file.input.read(code.offset + 16 + 2L * at, units * 2)
            until = at + units
        }
        window.seek(window.size - (until - at) * 2)
        val first = window.readU16Le()
        val op = first and 255
        val opcode = if (op == 0) first else op
        if (opcode in 0xfa..0xff && dex.header.version < (if (opcode >= 0xfe) 39 else 38)) {
            throw IllegalArgumentException("Invalid opcode $opcode for DEX ${dex.header.version}")
        }
        val width = if (opcode > 255) payloadWidth(opcode, at, window) else widths[op]
        require(width in 1..remaining) { "Unknown or truncated DEX instruction at $at" }
        dex.chargeCodeUnits(width)
        val kind = references[op]
        val id = when {
            kind == null -> -1
            op == 0x1b -> window.readU32Le().toInt()
            else -> window.readU16Le()
        }
        val proto = if (op == 0xfa || op == 0xfb) {
            window.skip(2)
            window.readU16Le()
        } else -1
        if (op == 0x26 || op == 0x2b || op == 0x2c) {
            checkPayload(dex, code, op, at, window.readU32Le().toInt())
        }
        val action = visit(at, opcode, width, kind, id, proto)
        if (action != DexVisit.CONTINUE) return action
        at += width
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
