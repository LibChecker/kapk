package io.github.libchecker.kapk.io

import org.khronos.webgl.Int8Array

internal actual fun Int8Array.asBlock(): ByteArray = unsafeCast<ByteArray>()
