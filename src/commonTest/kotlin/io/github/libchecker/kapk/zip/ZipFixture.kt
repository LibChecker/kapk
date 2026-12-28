package io.github.libchecker.kapk.zip

internal fun le(value: Long, width: Int) = ByteArray(width) { (value ushr (it * 8)).toByte() }
internal fun u16(value: Int) = le(value.toLong(), 2)
internal fun u32(value: Long) = le(value, 4)
internal fun u64(value: Long) = le(value, 8)

internal fun ByteArray.patch(offset: Int, value: Long, width: Int = 4): ByteArray =
    copyOf().also { le(value, width).copyInto(it, offset) }

internal class Member(
    val name: ByteArray,
    val method: Int = 0,
    val flags: Int = 0,
    val wide: Boolean = false,
    val offsetOnly: Boolean = false,
    val extra: ByteArray = byteArrayOf(),
    val signedDescriptor: Boolean = true,
    val payload: ByteArray? = null,
) {
    val body = when {
        method == 8 && payload != null -> {
            require(payload.size <= 65535)
            byteArrayOf(1) + u16(payload.size) + u16(payload.size.inv()) + payload
        }
        payload != null -> payload
        method == 8 -> "cb48cdc9c90700".hexToByteArray()
        else -> "hello".encodeToByteArray()
    }
    private val crc = u32(if (payload == null) 0x3610a686 else Crc32().apply { update(payload) }.value)
    private val plainSize = payload?.size?.toLong() ?: 5L
    private val sizes = u32(body.size.toLong()) + u32(plainSize)
    private val fields = u16(if (wide || offsetOnly) 45 else 20) + u16(flags) + u16(method) + u32(0)
    private val zipSizes = u64(plainSize) + u64(body.size.toLong())
    private val descriptor = flags and 8 != 0

    fun local(): ByteArray {
        val padding = u16(0xcafe) + u16(1) + byteArrayOf(7)
        val extra = if (wide) u16(1) + u16(16) + zipSizes + padding else padding
        val header = u32(0x04034b50) + fields + (if (descriptor) u32(0) else crc) +
            (if (wide) u64(-1) else if (descriptor) u64(0) else sizes) +
            u16(name.size) + u16(extra.size) + name + extra
        if (!descriptor) return header + body
        return header + body + (if (signedDescriptor) u32(0x08074b50) else byteArrayOf()) +
            crc + (if (wide) u64(body.size.toLong()) + u64(plainSize) else sizes)
    }

    fun central(offset: Long): ByteArray {
        val extension = when {
            wide -> u16(1) + u16(24) + zipSizes + u64(offset)
            offsetOnly -> u16(1) + u16(8) + u64(offset)
            else -> byteArrayOf()
        } + extra
        return u32(0x02014b50) + u16(45) + fields + crc + (if (wide) u64(-1) else sizes) +
            u16(name.size) + u16(extension.size) + u16(1) + ByteArray(8) +
            u32(if (wide || offsetOnly) -1 else offset) + name + extension + byteArrayOf(1)
    }
}

internal class ZipFixture(
    vararg members: Member,
    zip64: Boolean = false,
    comment: ByteArray = byteArrayOf(),
    prefix: Long = 0,
) {
    val central: Int
    val end64: Int
    val end: Int
    val bytes: ByteArray

    init {
        var local = byteArrayOf()
        var records = byteArrayOf()
        for (member in members) {
            records += member.central(prefix + local.size)
            local += member.local()
        }
        central = local.size
        end64 = central + records.size
        val count = members.size.toLong()
        val length = records.size.toLong()
        val extension = if (zip64) {
            u32(0x06064b50) + u64(44) + u16(45) + u16(45) + u64(0) +
                u64(count) + u64(count) + u64(length) + u64(prefix + central) +
                u32(0x07064b50) + u32(0) + u64(prefix + end64) + u32(1)
        } else byteArrayOf()
        end = end64 + extension.size
        val summary = if (zip64) ByteArray(12) { -1 }
        else u16(members.size) + u16(members.size) + u32(length) + u32(central.toLong())
        bytes = local + records + extension + u32(0x06054b50) + u32(0) +
            summary + u16(comment.size) + comment
    }
}
