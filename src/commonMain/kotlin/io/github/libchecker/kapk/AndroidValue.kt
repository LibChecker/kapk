package io.github.libchecker.kapk

import io.github.libchecker.kapk.binary.StringPool
import io.github.libchecker.kapk.io.BinaryReader

/** Android Res_value. The original type and 32 data bits survive unknown value types. */
data class AndroidValue(val type: Int, val data: Int, val text: String? = null) {
    val reference: Int? get() = data.takeIf { type == 1 }
    val integer: Int? get() = data.takeIf { type == 16 || type == 17 }
    val boolean: Boolean? get() = if (type == 18) data != 0 else null
    val float: Float? get() = if (type == 4) Float.fromBits(data) else null

    /** Coerce only literal Android boolean and integer types. References stay unresolved. */
    fun asBoolean(): Boolean? = if (type in 16..18) data != 0 else null
}

internal fun BinaryReader.valueBits(): AndroidValue {
    val size = readU16Le()
    require(size >= 8 && size - 2 <= remaining)
    skip(1)
    val type = readU8()
    val data = readU32Le()
    return AndroidValue(type, data.toInt())
}

internal suspend fun AndroidValue.withText(pool: StringPool?): AndroidValue =
    if (type == 3) copy(text = requireNotNull(pool).get(data.toLong() and 0xffffffffL)) else this

internal suspend fun BinaryReader.typedValue(pool: StringPool?) = valueBits().withText(pool)
