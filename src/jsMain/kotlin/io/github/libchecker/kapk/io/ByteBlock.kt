package io.github.libchecker.kapk.io

import org.khronos.webgl.Int8Array

internal actual fun Int8Array.asBlock(): ByteArray = unsafeCast<ByteArray>()

internal actual fun Int8Array.copyBlock(start: Int, target: ByteArray, offset: Int, count: Int) {
    target.unsafeCast<Int8Array>().set(subarray(start, start + count), offset)
}
