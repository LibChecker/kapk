package io.github.libchecker.kapk.container

import io.github.libchecker.kapk.binary.checkedInt
import io.github.libchecker.kapk.io.BinaryReader
import io.github.libchecker.kapk.io.BudgetExceeded
import io.github.libchecker.kapk.io.Limit
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

// Field numbers follow bundletool's commands.proto and targeting.proto. Only traverse
// known submessages, so unrecognized fields cannot trigger unbounded recursion.
private class WireBudget(val context: CoroutineContext, var fields: Int = 100_000)

private fun BinaryReader.varint(): Long {
    var result = 0L
    for (shift in 0..63 step 7) {
        val next = readU8()
        require(shift != 63 || next <= 1)
        result = result or ((next and 127).toLong() shl shift)
        if (next < 128) return result
    }
    throw IllegalArgumentException("Invalid protobuf varint")
}

private class Proto(input: BinaryReader, private val budget: WireBudget) {
    private val integers = mutableMapOf<Int, Long>()
    private val messages = mutableMapOf<Int, MutableList<BinaryReader>>()

    init {
        while (input.remaining > 0) {
            if (--budget.fields < 0) throw BudgetExceeded(Limit.NODES)
            if (budget.fields % 256 == 0) budget.context.ensureActive()
            val key = input.varint()
            require(key in 8..0xffffffffL)
            val id = (key ushr 3).toInt()
            when (key.toInt() and 7) {
                0 -> integers[id] = input.varint()
                1 -> input.skip(8)
                2 -> messages.getOrPut(id) { mutableListOf() }.add(input.readWindow(input.varint().checkedInt()))
                5 -> input.skip(4)
                else -> throw UnsupportedOperationException("Unsupported protobuf wire type")
            }
        }
    }

    fun number(id: Int) = (integers[id] ?: 0L).checkedInt()
    fun has(id: Int) = id in messages
    fun otherThan(vararg supported: Int) = messages.keys.any { it !in supported } || integers.isNotEmpty()
    fun children(id: Int) = messages[id].orEmpty().map { Proto(it, budget) }
    fun one(id: Int): Proto? {
        require((messages[id]?.size ?: 0) <= 1) { "Repeated singleton protobuf field" }
        return children(id).singleOrNull()
    }

    fun texts(id: Int) = messages[id].orEmpty().map {
        require(it.size <= 65535)
        it.readBytes(it.size).decodeToString(throwOnInvalidSequence = true)
    }

    fun text(id: Int): String? {
        require((messages[id]?.size ?: 0) <= 1)
        return texts(id).singleOrNull()
    }
}

private val abis = listOf("", "armeabi", "armeabi-v7a", "arm64-v8a", "x86", "x86_64", "mips", "mips64", "riscv64")
private val densities = listOf(0, 0, 120, 160, 213, 240, 320, 480, 640)

private fun <T> Proto.choices(decode: (Proto) -> T) = Choices(children(1).map(decode), children(2).map(decode))

private fun Proto.targeting(variant: Boolean): Targeting {
    val sdk = one(if (variant) 1 else 5)?.choices { it.one(1)?.number(1) ?: 0 }
    val abi = one(if (variant) 2 else 1)?.choices {
        abis.getOrNull(it.number(1))?.takeIf(String::isNotEmpty)
            ?: throw UnsupportedOperationException("Unknown ABI")
    }
    val density = one(if (variant) 3 else 4)?.choices {
        val dpi = if (it.number(2) > 0) it.number(2) else densities.getOrNull(it.number(1))
        dpi?.takeIf { value -> value in 1..65535 } ?: throw UnsupportedOperationException("Unknown screen density")
    }
    val languages = if (variant) null else one(3)?.let { Choices(it.texts(1), it.texts(2)) }
    val unsupported = if (variant) otherThan(1, 2, 3) else otherThan(1, 3, 4, 5)
    return Targeting(sdk, abi, density, languages, unsupported)
}

internal suspend fun bundleToc(bytes: ByteArray): Pair<String?, List<Variant>> {
    val root = Proto(BinaryReader(bytes), WireBudget(currentCoroutineContext()))
    val variants = root.children(1).map { variant ->
        val members = mutableListOf<Descriptor>()
        for (set in variant.children(2)) {
            val module = set.one(1)
            val name = module?.text(1) ?: "base"
            val onDemand = module?.number(6) == 2
            val conditional = module?.one(5)?.otherThan() == true
            for (apk in set.children(2)) {
                val path = requireNotNull(apk.text(2)) { "Missing APK path" }
                val split = apk.one(3)
                val supported = split != null || apk.has(4)
                val base = apk.has(4) || (name == "base" && split?.number(2) == 1)
                val target = apk.one(1)?.targeting(false) ?: Targeting()
                members += Descriptor(
                    path, base, if (conditional || !supported) target.copy(unsupported = true) else target,
                    name, onDemand, split?.text(1)?.ifBlank { null },
                    bundleConfig = split != null && split.number(2) != 1,
                )
            }
        }
        Variant(variant.number(3), members, variant.one(1)?.targeting(true) ?: Targeting())
    }
    return root.text(4) to variants
}
