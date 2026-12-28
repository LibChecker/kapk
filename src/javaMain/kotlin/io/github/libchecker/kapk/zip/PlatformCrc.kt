package io.github.libchecker.kapk.zip

import java.util.zip.CRC32

internal actual fun crc32(): Checksum = object : Checksum {
    private val delegate = CRC32()
    override val value get() = delegate.value
    override fun update(bytes: ByteArray, offset: Int, count: Int) = delegate.update(bytes, offset, count)
}
