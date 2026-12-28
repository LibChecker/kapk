package io.github.libchecker.kapk.io

// The JVM inflater probes EOF even after a complete stream and checks finished() itself.
internal actual fun endOfCompressedInput(): Long = -1L
