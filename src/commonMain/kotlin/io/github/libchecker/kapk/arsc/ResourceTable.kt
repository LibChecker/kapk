package io.github.libchecker.kapk.arsc

import io.github.libchecker.kapk.AndroidValue
import io.github.libchecker.kapk.ResourceConfig
import io.github.libchecker.kapk.ResourceValue
import io.github.libchecker.kapk.binary.BinaryInput
import io.github.libchecker.kapk.binary.Chunk
import io.github.libchecker.kapk.binary.NO_INDEX
import io.github.libchecker.kapk.binary.StringPool
import io.github.libchecker.kapk.binary.checkedInt
import io.github.libchecker.kapk.io.BudgetExceeded
import io.github.libchecker.kapk.io.Limit
import io.github.libchecker.kapk.typedValue
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

private data class TypeChunk(
    val chunk: Chunk,
    val pkg: String,
    val typeName: String,
    val keys: StringPool,
    val config: ResourceConfig,
    val flags: Int,
    val count: Int,
    val entriesStart: Long,
) {
    suspend fun lookup(id: Int, strings: StringPool?): ResourceValue? {
        val index = id and 0xffff
        val offset = when (flags) {
            0 -> {
                if (index >= count) return null
                val value = chunk.read(chunk.headerSize + index * 4L, 4).readU32Le()
                if (value == NO_INDEX) return null
                value
            }
            2 -> {
                if (index >= count) return null
                val value = chunk.read(chunk.headerSize + index * 2L, 2).readU16Le()
                if (value == 0xffff) return null
                value * 4L
            }
            else -> sparseOffset(index) ?: return null
        }
        val at = entriesStart + offset
        val entry = chunk.read(at, 8)
        val sizeOrKey = entry.readU16Le()
        val entryFlags = entry.readU16Le()
        val keyOrData = entry.readU32Le()
        if (entryFlags and 1 != 0) throw UnsupportedOperationException("Complex resource bag")
        val key: Long
        val value: AndroidValue
        if (entryFlags and 8 != 0) {
            key = sizeOrKey.toLong()
            val type = entryFlags ushr 8
            val text = if (type == 3) requireNotNull(strings).get(keyOrData) else null
            value = AndroidValue(type, keyOrData.toInt(), text)
        } else {
            require(sizeOrKey >= 8)
            key = keyOrData
            value = chunk.read(at + sizeOrKey, 8).typedValue(strings)
        }
        return ResourceValue(id, pkg, typeName, keys.get(key), config, value)
    }

    private suspend fun sparseOffset(index: Int): Long? {
        var low = 0
        var high = count - 1
        while (low <= high) {
            val mid = (low + high) ushr 1
            val pair = chunk.read(chunk.headerSize + 4L * mid, 4)
            val key = pair.readU16Le()
            when {
                key < index -> low = mid + 1
                key > index -> high = mid - 1
                else -> return pair.readU16Le() * 4L
            }
        }
        return null
    }
}

/** Indexes type/configuration headers. Strings and entry bodies are read on demand. */
internal class ResourceTable private constructor() {
    private val types = mutableMapOf<Int, MutableList<TypeChunk>>()
    private var strings: StringPool? = null
    private var chunksLeft = 131072

    fun locales(): Set<String> = buildSet {
        for (variants in types.values) {
            for (type in variants) type.config.locale?.let { add(it) }
        }
    }

    suspend fun values(
        id: Int,
        include: (ResourceConfig) -> Boolean = { true },
    ): List<ResourceValue> {
        val matches = mutableListOf<ResourceValue>()
        val context = currentCoroutineContext()
        for (type in types[id ushr 16].orEmpty()) {
            context.ensureActive()
            if (include(type.config)) type.lookup(id, strings)?.let { matches.add(it) }
        }
        return matches
    }

    private suspend inline fun children(parent: Chunk, visit: (Chunk) -> Unit) {
        var cursor = parent.body
        val context = currentCoroutineContext()
        while (cursor < parent.end) {
            context.ensureActive()
            if (chunksLeft-- <= 0) throw BudgetExceeded(Limit.NODES)
            val child = Chunk.read(parent.file, cursor, parent.end)
            visit(child)
            cursor = child.end
        }
    }

    private suspend fun readPackage(pkg: Chunk) {
        require(pkg.headerSize >= 284)
        val header = pkg.read(8, pkg.headerSize - 8)
        val packageId = header.readU32Le().checkedInt()
        require(packageId <= 255)
        val name = CharArray(128) { header.readU16Le().toChar() }.concatToString().substringBefore('\u0000')
        suspend fun pool(relative: Long): StringPool {
            require(relative in pkg.headerSize.toLong() until pkg.size)
            return StringPool.read(Chunk.read(pkg.file, pkg.start + relative, pkg.end), maxStrings = 1_048_576)
        }
        val typeNames = pool(header.readU32Le())
        header.skip(4)
        val keys = pool(header.readU32Le())
        header.skip(4)
        val bias = if (header.remaining >= 4) header.readU32Le().checkedInt() else 0
        require(bias <= 254)
        val specs = mutableMapOf<Int, Int>()
        children(pkg) { chunk ->
            if (chunk.type == 0x202) {
                require(chunk.headerSize >= 16)
                val spec = chunk.read(8, 8)
                val id = spec.readU8()
                spec.skip(3)
                val count = spec.readU32Le().checkedInt()
                require(id in 1..(255 - bias) && count <= 65536 && count * 4L <= chunk.end - chunk.body)
                require(specs.put(id, count) == null)
            }
            if (chunk.type != 0x201) return@children
            require(chunk.headerSize >= 32)
            val type = chunk.read(8, 12)
            val id = type.readU8()
            val flags = type.readU8()
            type.skip(2)
            val count = type.readU32Le().checkedInt()
            val entries = type.readU32Le()
            require(id in 1..(255 - bias) && flags in 0..2 && count <= (specs[id] ?: 65536))
            val stride = if (flags == 2) 2 else 4
            require(entries in (chunk.headerSize + count * stride).toLong()..chunk.size)
            if (count == 0) return@children
            val key = (packageId shl 8) or (id + bias)
            val variants = types.getOrPut(key) { mutableListOf() }
            variants += TypeChunk(
                chunk, name, typeNames.get(id - 1L), keys, chunk.configuration(), flags, count, entries,
            )
        }
    }

    companion object {
        suspend fun read(file: BinaryInput, size: Long): ResourceTable {
            val root = Chunk.read(file, 0, size)
            require(root.type == 2 && root.size == size && root.headerSize >= 12)
            val expected = root.read(8, 4).readU32Le()
            val table = ResourceTable()
            var packages = 0L
            table.children(root) {
                when (it.type) {
                    1 -> {
                        require(table.strings == null)
                        table.strings = StringPool.read(it, maxStrings = 2_000_000)
                    }
                    0x200 -> {
                        if (++packages > 256) throw BudgetExceeded(Limit.NODES)
                        table.readPackage(it)
                    }
                }
            }
            require(packages == expected)
            return table
        }
    }
}
