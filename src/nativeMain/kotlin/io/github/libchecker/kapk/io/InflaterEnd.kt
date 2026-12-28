package io.github.libchecker.kapk.io

import okio.EOFException

// Okio Native stops requesting input at Z_STREAM_END. An extra request means truncation.
internal actual fun endOfCompressedInput(): Long = throw EOFException()
