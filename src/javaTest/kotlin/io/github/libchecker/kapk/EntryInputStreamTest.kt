package io.github.libchecker.kapk

import io.github.libchecker.kapk.zip.*
import java.io.IOException
import kotlinx.coroutines.test.runTest
import kotlin.test.*

class EntryInputStreamTest {
    @Test fun legacyNameAndIndependentCursors() = runTest {
        val name = "café.txt"
        val raw = name.toByteArray(Charsets.ISO_8859_1)
        val data = ByteArray(30000) { (255 - it).toByte() }
        val bytes = ZipFixture(Member(raw, method = 8, flags = 8, payload = data)).bytes
        Apk.open(bytes, ApkOptions(maxBufferBytes = 1)).use { apk ->
            val entry = apk.entries().getOrThrow().single()
            assertEquals(name, entry.nameOrDecode(Charsets.ISO_8859_1))
            val input = apk.openInputStream(entry)
            input.use {
                assertEquals(255, it.read())
                assertEquals(0, it.read(byteArrayOf()))
                assertFailsWith<IndexOutOfBoundsException> { it.read(data, -1, 1) }
                apk.openInputStream(entry).use { other -> assertContentEquals(data, other.readBytes()) }
                assertEquals(9999L, it.skip(9999))
                assertContentEquals(data.copyOfRange(10000, data.size), it.readBytes())
                assertEquals(-1, it.read())
            }
            input.close()
            assertFailsWith<IOException> { input.read() }
        }
    }

    @Test fun emptyAndCorruptEntries() = runTest {
        val bytes = ZipFixture(member("a", byteArrayOf(), true), member("b", byteArrayOf(1))).bytes
        val offset = Apk.open(bytes).use { apk ->
            val (empty, bad) = apk.entries().getOrThrow()
            apk.openInputStream(empty).use { assertEquals(-1, it.read()) }
            apk.dataOffset(bad).getOrThrow().toInt()
        }
        bytes[offset] = 2
        Apk.open(bytes).use { apk ->
            val entry = apk.entries().getOrThrow().last()
            apk.openInputStream(entry).use { assertEquals(2, it.read()) }
            val error = assertFailsWith<IOException> { apk.openInputStream(entry).use { it.readBytes() } }
            assertEquals(IssueKind.INTEGRITY, assertIs<ApkException>(error.cause).issue.kind)
        }
    }
}
