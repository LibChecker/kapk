package io.github.libchecker.kapk.arsc

import io.github.libchecker.kapk.ResourceConfig
import io.github.libchecker.kapk.binary.Chunk
import io.github.libchecker.kapk.binary.checkedInt

internal suspend fun Chunk.configuration(): ResourceConfig {
    val length = read(20, 4).readU32Le().checkedInt()
    require(length in 12..(headerSize - 20))
    val bytes = read(20, length).readBytes(length)

    fun u8(at: Int) = if (at in bytes.indices) bytes[at].toInt() and 255 else 0
    fun u16(at: Int) = u8(at) or (u8(at + 1) shl 8)
    fun ascii(at: Int, width: Int): String {
        if (at + width > length) return ""
        val end = (at until at + width).firstOrNull { bytes[it] == 0.toByte() } ?: (at + width)
        require((at until end).all { u8(it) in 1..127 })
        return bytes.decodeToString(at, end)
    }

    fun unpack(at: Int, base: Char): String {
        val a = u8(at)
        val b = u8(at + 1)
        if (a and 128 == 0) return ascii(at, 2)
        return charArrayOf(
            base + (b and 31),
            base + ((b ushr 5) or ((a and 3) shl 3)),
            base + ((a ushr 2) and 31),
        ).concatToString()
    }

    val language = unpack(8, 'a')
    val locale = if (language.isEmpty()) null else buildList {
        // Compiled Android tables still use the legacy ISO codes.
        add(when (val code = language.lowercase()) {
            "in" -> "id"
            "iw" -> "he"
            "ji" -> "yi"
            else -> code
        })
        if (u8(52) == 0) ascii(36, 4).takeIf { it.isNotEmpty() }?.let { add(it) }
        unpack(10, '0').takeIf { it.isNotEmpty() }?.let { add(it.uppercase()) }
        ascii(40, 8).takeIf { it.isNotEmpty() }?.let { add(it.lowercase()) }
        ascii(53, 8).takeIf { it.isNotEmpty() }?.let {
            add("u")
            add("nu")
            add(it)
        }
    }.joinToString("-")
    val other = (4 until length).any { i ->
        i !in 8..11 && i !in 36..47 && i !in 52..60 && bytes[i] != 0.toByte()
    }
    return ResourceConfig(locale, u16(14), u16(24), other)
}
