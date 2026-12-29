package io.github.libchecker.kapk.io

private val decoder: dynamic =
    js("typeof TextDecoder === 'undefined' ? null : new TextDecoder('utf-16le', {ignoreBOM:true})")

internal actual fun decodeUtf16(bytes: ByteArray, start: Int, chars: Int): String? {
    if (decoder == null) return null
    val value: String = decoder.decode(bytes.asDynamic().subarray(start, start + 2 * chars))
    // A replacement character can hide a lone surrogate. Retry with the code-unit reader.
    return value.takeIf { it.length == chars && '\uFFFD' !in it }
}
