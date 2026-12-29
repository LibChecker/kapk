package io.github.libchecker.kapk.libdeflate

import io.github.libchecker.kapk.Apk
import io.github.libchecker.kapk.ApkOptions
import io.github.libchecker.kapk.IssueKind
import io.github.libchecker.kapk.spi.InternalDecoderApi
import java.io.ByteArrayOutputStream
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlin.test.*

@OptIn(InternalDecoderApi::class)
class ProviderTest {
    private val bytes = ByteArray((2 shl 20) + 37) { (it * it + it / 23).toByte() }

    private fun pack(): ByteArray {
        val stream = ByteArrayOutputStream()
        val deflater = Deflater(6, true)
        try {
            DeflaterOutputStream(stream, deflater).use { it.write(bytes) }
        } finally {
            deflater.end()
        }
        return stream.toByteArray()
    }

    @Test fun callbacksStopMidStreamAndReportProducedBytes() {
        val backend = ProviderV1()
        val input = pack()
        val output = ByteArray(bytes.size + 7) { 42 }
        var calls = 0
        val stopped = backend.inflate(input, input.size, output, bytes.size) { ++calls == 4 }
        assertEquals(4, calls)
        assertTrue(stopped < 0)
        assertTrue(stopped.inv() in 1 until bytes.size)
        val failure = IllegalStateException("stop")
        assertSame(failure, assertFailsWith<IllegalStateException> {
            backend.inflate(input, input.size, output, bytes.size) { throw failure }
        })
        assertTrue(backend.inflate(input, input.size - 1, output, bytes.size) { false } < 0)
        assertEquals(bytes.size.inv(), backend.inflate(input, input.size, output, bytes.size - 1) { false })
        assertEquals(bytes.size, backend.inflate(input, input.size, output, bytes.size) { false })
        assertContentEquals(bytes, output.copyOf(bytes.size))
        assertTrue(output.takeLast(7).all { it == 42.toByte() })
    }

    @Test fun concurrentReadsFallbackAndKeepIntegrity() = runBlocking {
        val stream = ByteArrayOutputStream()
        ZipOutputStream(stream).use { zip ->
            zip.putNextEntry(ZipEntry("raw"))
            zip.write(bytes)
        }
        val input = stream.toByteArray()
        val before = Libdeflate.decodedEntries
        Apk.open(input, ApkOptions(maxBufferBytes = bytes.size)).use {
            assertContentEquals(bytes, it.readEntry("raw").getOrThrow())
        }
        assertEquals(before, Libdeflate.decodedEntries)
        Apk.open(input).use { apk ->
            List(4) { async(Dispatchers.Default) { apk.readEntry("raw").getOrThrow() } }
                .awaitAll().forEach { assertContentEquals(bytes, it) }
        }
        assertTrue(Libdeflate.decodedEntries > before)
        // A data descriptor follows the stream. Damage the payload, not its framing.
        input[42] = (input[42].toInt() xor 4).toByte()
        Apk.open(input).use {
            val issues = it.readEntry("raw").issues
            assertTrue(issues.any { issue -> issue.kind == IssueKind.INTEGRITY || issue.kind == IssueKind.MALFORMED })
        }
    }
}
