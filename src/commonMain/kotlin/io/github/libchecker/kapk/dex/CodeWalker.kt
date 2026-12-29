package io.github.libchecker.kapk.dex

import io.github.libchecker.kapk.DexCode
import io.github.libchecker.kapk.DexDeclaredMethod
import io.github.libchecker.kapk.DexTraversal
import io.github.libchecker.kapk.DexVisit
import io.github.libchecker.kapk.IssueKind
import io.github.libchecker.kapk.ParseIssue
import io.github.libchecker.kapk.UserCallbackFailure
import io.github.libchecker.kapk.asIssue
import io.github.libchecker.kapk.binary.MemoryInput
import io.github.libchecker.kapk.binary.checkedInt
import io.github.libchecker.kapk.io.BinaryReader
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Private to a walk. Only immutable resolved values reach public callbacks. */
internal class EncodedMethod(private val dex: DexAccess) {
    private val bytes = (dex.file.input as? MemoryInput)?.cursor()
    var classIndex = 0
    var ownerIndex = 0
    var index = 0
    var flags = 0
    var direct = false
    var offset = 0L

    private var registers = 0
    private var incoming = 0
    private var outgoing = 0
    private var tries = 0
    private var debug = 0L
    var units = 0
        private set

    /** Borrow a code header for this method. Materialize it only when it escapes to a typed visitor. */
    suspend fun readCode() {
        val withoutCode = flags and (0x100 or 0x400) != 0 // native or abstract
        require((offset == 0L) == withoutCode) { "Invalid method code offset" }
        if (offset == 0L) {
            units = 0
            return
        }
        dex.data(offset, 16, 4)
        val header = bytes?.apply { seek(offset.checkedInt()) } ?: dex.file.input.read(offset, 16)
        registers = header.readU16Le()
        incoming = header.readU16Le()
        outgoing = header.readU16Le()
        tries = header.readU16Le()
        debug = header.readU32Le()
        units = header.readU32Le().checkedInt()
        require(incoming <= registers && units > 0)
        if (debug != 0L) dex.data(debug, 1)
        val padding = if (tries > 0 && units % 2 != 0) 2 else 0
        dex.data(offset + 16, units * 2L + padding + tries * 8L)
    }

    suspend fun checkOwner() {
        val at = dex.file.methods.at(index)
        val method = bytes?.apply { seek(at.checkedInt()) } ?: dex.file.input.read(at, 2)
        require(method.readU16Le() == ownerIndex) { "Method is declared on another class" }
    }

    suspend fun resolve(): DexDeclaredMethod {
        val method = dex.method(index)
        require(method.owner == dex.type(ownerIndex)) { "Method is declared on another class" }
        readCode()
        val code = if (units == 0) null else DexCode(offset, registers, incoming, outgoing, tries, debug, units)
        return DexDeclaredMethod(index, method, flags, direct, code)
    }
}

/** Recover at a known boundary only. A corrupt class_data_item does not invalidate later classes. */
internal class CodeWalker(private val dex: DexAccess, private val issues: MutableList<ParseIssue>) {
    private var classes = 0
    private var methods = 0
    var instructions = 0
    private var stopped = false
    var exhausted = false
        private set

    fun summary() = DexTraversal(classes, methods, instructions, stopped)

    fun stop() {
        stopped = true
    }

    fun record(where: String, error: Exception) {
        if (error is UserCallbackFailure) throw error
        val issue = error.asIssue()
        issues += issue.copy(message = "$where: ${issue.message}")
        if (issue.kind == IssueKind.BUDGET || issues.size >= 1024) exhausted = true
    }

    suspend inline fun <T> operand(method: Int, position: Int, read: () -> T): T? = try {
        read()
    } catch (e: Exception) {
        record("method $method at code unit $position", e)
        if (exhausted) throw ScanLimit()
        null
    }

    internal class ScanLimit : Exception()

    suspend fun walk(
        select: suspend (Int, Int, BinaryReader) -> Boolean,
        visit: suspend (EncodedMethod) -> DexVisit,
    ) {
        val context = currentCoroutineContext()
        val memory = (dex.file.input as? MemoryInput)?.cursor()
        val current = EncodedMethod(dex)
        for (ordinal in 0 until dex.header.classes) {
            context.ensureActive()
            if (exhausted || stopped) break
            try {
                dex.charge()
                val def = memory?.windowAt(dex.file.classes.at(ordinal).checkedInt(), 32) ?: dex.classDef(ordinal)
                val ownerIndex = def.readU32Le().checkedInt()
                dex.file.types.at(ownerIndex)
                classes++
                if (!select(ownerIndex, ordinal, def) || exhausted || stopped) continue
                def.seek(24)
                val start = def.readU32Le()
                if (start == 0L) continue
                val cursor = DexCursor(dex, start)
                // Up to five bytes per ULEB. Check the window once per record, even for
                // resident input. BinaryReader still rejects a truncated final record.
                if (cursor.buffer.remaining < 20) cursor.refill()
                val static = cursor.buffer.uleb()
                val instance = cursor.buffer.uleb()
                val direct = cursor.buffer.uleb()
                val virtual = cursor.buffer.uleb()
                require(static.toLong() + instance <= dex.header.fields && direct.toLong() + virtual <= dex.header.methods)
                for (list in 0..1) {
                    val count = if (list == 0) static else instance
                    var field = 0L
                    repeat(count) { i ->
                        if (i % 128 == 0) context.ensureActive()
                        dex.charge()
                        if (cursor.buffer.remaining < 10) cursor.refill()
                        val delta = cursor.buffer.unsignedLeb()
                        require(i == 0 || delta > 0)
                        field += delta
                        dex.file.fields.at(field.checkedInt())
                        cursor.buffer.unsignedLeb()
                    }
                }
                // Direct and virtual lists each restart the delta-encoded method ID at zero.
                current.classIndex = ordinal
                current.ownerIndex = ownerIndex
                var skipClass = false
                for (group in 0..1) {
                    if (skipClass) break
                    current.direct = group == 0
                    val count = if (current.direct) direct else virtual
                    var method = 0L
                    for (i in 0 until count) {
                        context.ensureActive()
                        dex.charge()
                        if (cursor.buffer.remaining < 15) cursor.refill()
                        val delta = cursor.buffer.unsignedLeb()
                        require(i == 0 || delta > 0)
                        method += delta
                        val index = method.checkedInt()
                        dex.file.methods.at(index)
                        current.index = index
                        current.flags = cursor.buffer.unsignedLeb().toInt()
                        current.offset = cursor.buffer.unsignedLeb()
                        methods++
                        val action = try {
                            visit(current)
                        } catch (_: ScanLimit) {
                            return
                        } catch (e: Exception) {
                            record("class $ordinal method $index", e)
                            if (exhausted) return
                            continue
                        }
                        context.ensureActive()
                        if (action == DexVisit.STOP) {
                            stopped = true
                            return
                        }
                        if (action == DexVisit.SKIP_CLASS) {
                            skipClass = true
                            break
                        }
                    }
                }
            } catch (e: Exception) {
                record("class $ordinal", e)
            }
        }
        context.ensureActive()
    }
}
