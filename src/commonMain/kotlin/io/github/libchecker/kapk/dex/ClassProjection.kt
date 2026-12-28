package io.github.libchecker.kapk.dex

import io.github.libchecker.kapk.DexAnnotation
import io.github.libchecker.kapk.DexAnnotationQuery
import io.github.libchecker.kapk.DexAnnotationSite
import io.github.libchecker.kapk.DexVisibility
import io.github.libchecker.kapk.binary.MemoryInput
import io.github.libchecker.kapk.binary.checkedInt
import io.github.libchecker.kapk.io.BinaryReader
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
            val prefix = candidates.firstOrNull()?.filter?.ownerPrefix?.takeIf { name ->
                candidates.all { it.filter.ownerPrefix == name }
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
        result: MutableList<DexAnnotation>,
    ) {
        val wanted = checkNotNull(annotation)
        definition.seek(20)
        val directory = definition.readU32Le()
        if (directory == 0L) return
        checkOwner(type)
        dex.data(directory, 16, 4)
        bytes.seek(directory.checkedInt())
        val set = dex.checkedClassSet(directory, bytes)
        if (set == 0L) return
        dex.data(set, 4, 4)
        bytes.seek(set.checkedInt())
        val count = bytes.readU32Le().checkedInt()
        dex.data(set + 4, count * 4L, 4)
        dex.charge(count)
        var owner: String? = null
        var previous = -1
        for (i in 0 until count) {
            if (i % 128 == 0) context.ensureActive()
            bytes.seek(set.toInt() + 4 + i * 4)
            val at = bytes.readU32Le()
            dex.data(at, 1)
            bytes.seek(at.checkedInt())
            val visibility = bytes.readU8()
            require(visibility in 0..2)
            val id = bytes.uleb()
            require(id > previous)
            previous = id
            val valueOffset = bytes.position
            if (!dex.typeMatches(bytes, id, wanted, true, context)) continue
            val cursor = DexCursor(dex, valueOffset.toLong())
            val fields = EncodedValues(dex, cursor, bytes).elements(0, elements, true)
            if (owner == null) owner = dex.materializeOwner(type)
            result += DexAnnotation(
                owner, DexAnnotationSite.CLASS, null, null,
                DexVisibility.entries[visibility], wanted, fields,
            )
        }
    }
}
