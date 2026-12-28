package io.github.libchecker.kapk.dex

import io.github.libchecker.kapk.DexCode
import io.github.libchecker.kapk.DexDeclaredMethod
import io.github.libchecker.kapk.DexTraversal
import io.github.libchecker.kapk.DexVisit
import io.github.libchecker.kapk.IssueKind
import io.github.libchecker.kapk.ParseIssue
import io.github.libchecker.kapk.UserCallbackFailure
import io.github.libchecker.kapk.asIssue
import io.github.libchecker.kapk.binary.checkedInt
import io.github.libchecker.kapk.io.BinaryReader
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal class EncodedMethod(
    val classIndex: Int,
    val ownerIndex: Int,
    val index: Int,
    val flags: Int,
    val direct: Boolean,
    val offset: Long,
) {
    suspend fun code(dex: DexAccess): DexCode? {
        val withoutCode = flags and (0x100 or 0x400) != 0 // native or abstract
        require((offset == 0L) == withoutCode) { "Invalid method code offset" }
        if (offset == 0L) return null
        dex.data(offset, 16, 4)
        val header = dex.file.input.read(offset, 16)
        val registers = header.readU16Le()
        val incoming = header.readU16Le()
        val outgoing = header.readU16Le()
        val tries = header.readU16Le()
        val debug = header.readU32Le()
        val units = header.readU32Le().checkedInt()
        require(incoming <= registers && units > 0)
        if (debug != 0L) dex.data(debug, 1)
        val padding = if (tries > 0 && units % 2 != 0) 2 else 0
        dex.data(offset + 16, units * 2L + padding + tries * 8L)
        return DexCode(offset, registers, incoming, outgoing, tries, debug, units)
    }

    suspend fun checkOwner(dex: DexAccess) {
        val owner = dex.file.input.read(dex.file.methods.at(index), 2).readU16Le()
        require(owner == ownerIndex) { "Method is declared on another class" }
    }

    suspend fun resolve(dex: DexAccess): DexDeclaredMethod {
        val method = dex.method(index)
        require(method.owner == dex.type(ownerIndex)) { "Method is declared on another class" }
        return DexDeclaredMethod(index, method, flags, direct, code(dex))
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
        for (ordinal in 0 until dex.header.classes) {
            context.ensureActive()
            if (exhausted || stopped) break
            try {
                dex.charge()
                val def = dex.classDef(ordinal)
                val ownerIndex = def.readU32Le().checkedInt()
                dex.file.types.at(ownerIndex)
                classes++
                if (!select(ownerIndex, ordinal, def) || exhausted || stopped) continue
                def.seek(24)
                val start = def.readU32Le()
                if (start == 0L) continue
                val cursor = DexCursor(dex, start)
                val static = cursor.index()
                val instance = cursor.index()
                val direct = cursor.index()
                val virtual = cursor.index()
                require(static.toLong() + instance <= dex.header.fields && direct.toLong() + virtual <= dex.header.methods)
                for (count in intArrayOf(static, instance)) {
                    var field = 0L
                    repeat(count) { i ->
                        if (i % 128 == 0) context.ensureActive()
                        dex.charge()
                        val delta = cursor.unsigned()
                        require(i == 0 || delta > 0)
                        field += delta
                        dex.file.fields.at(field.checkedInt())
                        cursor.unsigned()
                    }
                }
                // Direct and virtual lists each restart the delta-encoded method ID at zero.
                var skipClass = false
                for (group in 0..1) {
                    if (skipClass) break
                    val count = if (group == 0) direct else virtual
                    var method = 0L
                    for (i in 0 until count) {
                        context.ensureActive()
                        dex.charge()
                        val delta = cursor.unsigned()
                        require(i == 0 || delta > 0)
                        method += delta
                        val index = method.checkedInt()
                        dex.file.methods.at(index)
                        val flags = cursor.unsigned().toInt()
                        val offset = cursor.unsigned()
                        methods++
                        val action = try {
                            visit(EncodedMethod(ordinal, ownerIndex, index, flags, group == 0, offset))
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
