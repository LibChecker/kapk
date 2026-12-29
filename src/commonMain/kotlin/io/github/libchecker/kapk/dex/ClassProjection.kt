package io.github.libchecker.kapk.dex

import io.github.libchecker.kapk.DexAnnotation
import io.github.libchecker.kapk.DexAnnotationQuery
import io.github.libchecker.kapk.DexAnnotationSite
import io.github.libchecker.kapk.DexClassProgress
import io.github.libchecker.kapk.DexReferenceKind
import io.github.libchecker.kapk.DexVisibility
import io.github.libchecker.kapk.binary.MemoryInput
import io.github.libchecker.kapk.binary.checkedInt
import io.github.libchecker.kapk.io.BinaryReader
import io.github.libchecker.kapk.io.BudgetExceeded
import io.github.libchecker.kapk.io.Limit
import io.github.libchecker.kapk.userCallback
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.ensureActive

/** One bounded cursor per scan. The ordinary value decoder runs only on selected annotations. */
internal class ClassProjection private constructor(
    private val dex: DexAccess,
    private val bytes: BinaryReader,
    private val context: CoroutineContext,
    private val annotation: String?,
    private val prefix: String?,
) {
    companion object {
        fun forClass(dex: DexAccess, name: String, context: CoroutineContext): ClassProjection {
            val source = dex.file.input as MemoryInput
            return ClassProjection(dex, source.cursor(), context, name, null)
        }

        fun create(
            dex: DexAccess,
            query: DexAnnotationQuery?,
            candidates: List<Candidate>,
            context: CoroutineContext,
        ): ClassProjection? {
            val input = dex.file.input as? MemoryInput ?: return null
            val tag = query?.takeIf {
                it.sites.size == 1 && DexAnnotationSite.CLASS in it.sites && it.owners == null
            }?.types?.singleOrNull()
            val prefix = candidates.firstNotNullOfOrNull { it.filter.ownerPrefix }?.takeIf { name ->
                candidates.all { it.filter.ownerPrefix == null || it.filter.ownerPrefix == name }
            }
            if (query != null && tag == null) return null
            if (tag == null && prefix == null) return null
            return ClassProjection(dex, input.cursor(), context, tag, prefix)
        }
    }

    val checksPrefix get() = prefix != null
    private var lastOwner = -1
    private var matches = false

    fun acceptsOwner(owner: Int): Boolean {
        if (prefix == null) return true
        if (owner != lastOwner) checkOwner(owner)
        return matches
    }

    private fun checkOwner(owner: Int) {
        matches = dex.typeMatches(bytes, owner, prefix, false, context)
        lastOwner = owner
    }

    suspend fun annotations(
        type: Int,
        definition: BinaryReader,
        elements: Set<String>?,
        emit: (DexAnnotation) -> Unit,
    ) {
        if (!firstMatch(type, definition.u32At(20))) return
        return decodeMatches(type, elements, emit)
    }

    // Most classes do not match. Only a hit needs the suspendable value decoder.
    private suspend fun decodeMatches(
        type: Int,
        elements: Set<String>?,
        emit: (DexAnnotation) -> Unit,
    ) {
        var owner: String? = null
        do {
            val cursor = DexCursor(dex, valueOffset.toLong())
            val fields = EncodedValues(dex, cursor, bytes).elements(0, elements, true)
            if (owner == null) owner = dex.materializeOwner(type)
            emit(DexAnnotation(
                owner, DexAnnotationSite.CLASS, null, null,
                DexVisibility.entries[visibility], checkNotNull(annotation), fields,
            ))
        } while (nextMatch())
    }

    // This cursor belongs to one traversal. Each new class resets it, including after an error.
    private var next = 0
    private var remaining = 0
    private var previousType = -1
    private var visibility = 0
    private var valueOffset = 0

    private fun firstMatch(type: Int, directory: Long): Boolean {
        if (directory == 0L) return false
        checkOwner(type)
        dex.data(directory, 16, 4)
        bytes.seek(directory.checkedInt())
        val set = dex.checkedClassSet(directory, bytes)
        if (set == 0L) return false
        dex.data(set, 4, 4)
        bytes.seek(set.checkedInt())
        remaining = bytes.readU32Le().checkedInt()
        dex.data(set + 4, remaining * 4L, 4)
        dex.charge(remaining)
        next = bytes.position
        previousType = -1
        context.ensureActive()
        return nextMatch()
    }

    private fun nextMatch(): Boolean {
        val wanted = checkNotNull(annotation)
        while (remaining > 0) {
            if (remaining % 128 == 0) context.ensureActive()
            val at = bytes.u32At(next)
            next += 4
            remaining--
            dex.data(at, 1)
            bytes.seek(at.checkedInt())
            visibility = bytes.readU8()
            require(visibility in 0..2)
            val id = bytes.uleb()
            require(id > previousType)
            previousType = id
            valueOffset = bytes.position
            if (dex.typeMatches(bytes, id, wanted, true, context)) return true
        }
        return false
    }

    suspend fun intArrays(
        element: String,
        progress: DexClassProgress?,
        emit: (String, IntArray) -> Unit,
    ) {
        val access = (dex.file.input as MemoryInput).cursor()
        for (index in 0 until dex.header.classes) {
            if (index % 128 == 0) context.ensureActive()
            dex.charge()
            if (progress != null) userCallback { progress.onClass(index, dex.header.classes) }
            val definition = dex.file.classes.at(index).checkedInt()
            val type = access.u32At(definition).checkedInt()
            if (!firstMatch(type, access.u32At(definition + 20))) continue
            do {
                access.seek(valueOffset)
                val array = readArrayElement(access, element)
                if (array != null) {
                    val owner = dex.materializeOwner(type)
                    userCallback { emit(owner, array) }
                }
            } while (nextMatch())
        }
        context.ensureActive()
    }

    // Selected arrays can contain other kinds of values. Validate their references without
    // building a value tree. Report a malformed reference before visiting later elements.
    private fun validateReference(kind: Int, id: Int) {
        when (kind) {
            0x17 -> dex.stringMatches(bytes, id, null, false, context)
            0x18 -> dex.typeMatches(bytes, id, null, false, context)
            else -> if (dex.referenceKind(kind, id) == DexReferenceKind.METHOD_HANDLE) {
                require(id < dex.mapCount(8, 8, bytes, context))
            }
        }
    }

    private fun readArrayElement(input: BinaryReader, element: String): IntArray? {
        val count = input.uleb()
        require(count <= dex.header.strings)
        dex.charge(count)
        var previous = -1
        var selected: IntArray? = null
        repeat(count) {
            if (it % 128 == 0) context.ensureActive()
            val id = input.uleb()
            require(id > previous)
            previous = id
            when {
                !dex.stringMatches(bytes, id, element, true, context) -> dex.skipValue(input, 0, context)
                input.byteAt(input.position) == 0x1c -> selected = readInts(input)
                else -> {
                    // Distinct name IDs can alias the same string. Match the map's last value.
                    dex.skipValue(input, 0, context, ::validateReference)
                    selected = null
                }
            }
        }
        return selected
    }

    private fun readInts(input: BinaryReader): IntArray {
        dex.charge()
        input.skip(1)
        val count = input.uleb()
        require(count <= input.remaining)
        dex.charge(count)
        if (count > 0 && dex.limits.maxValueDepth < 1) throw BudgetExceeded(Limit.DEPTH)
        var result = IntArray(minOf(count, 64))
        var size = 0
        repeat(count) { i ->
            if (i % 128 == 0) context.ensureActive()
            val tag = input.byteAt(input.position)
            if (tag and 31 != 4) {
                dex.skipValue(input, 1, context, ::validateReference)
            } else {
                dex.charge()
                input.skip(1)
                val width = (tag ushr 5) + 1
                require(width <= 4)
                var bits = 0
                repeat(width) { bits = bits or (input.readU8() shl (it * 8)) }
                val shift = 32 - width * 8
                if (size == result.size) result = result.copyOf(minOf(count, size * 2))
                result[size++] = (bits shl shift) shr shift
            }
        }
        return if (size == result.size) result else result.copyOf(size)
    }
}
