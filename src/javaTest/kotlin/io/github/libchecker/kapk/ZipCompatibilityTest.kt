package io.github.libchecker.kapk

import io.github.libchecker.kapk.zip.Member
import io.github.libchecker.kapk.zip.ZipFixture
import kotlinx.coroutines.test.runTest
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.util.zip.ZipEntry
import kotlin.test.*

class ZipCompatibilityTest {
    @Test fun shortLastBlockAndRepeatedEof() = runTest {
        val bytes = ByteArray(32771) { (it * 31).toByte() }
        Apk.open(ZipFixture(member("test", bytes, true)).bytes).use { archive ->
            val entry = archive.entries().getOrThrow().single()
            archive.openInputStream(entry).use { stream ->
                assertEquals(0, stream.read())
                assertContentEquals(bytes.copyOfRange(1, bytes.size), stream.readBytes())
                assertEquals(0, stream.available())
                assertEquals(-1, stream.read())
            }
        }
    }

    @Test fun firstMatchAndOrdinalReads() {
        val name = "café.txt"
        val raw = name.toByteArray(Charsets.ISO_8859_1)
        val bytes = ZipFixture(Member(raw, wide = true), member(name, byteArrayOf(42), true)).bytes
        val file = File.createTempFile("kapk", ".zip")
        try {
            file.writeBytes(bytes)
            val zip = KapkZipFile(file, Charsets.ISO_8859_1)
            zip.use {
                val entries = it.entries().toList()
                assertEquals(listOf(name, name), entries.map { e -> e.name })
                val first = assertNotNull(it.getEntry(name))
                assertNull(it.getEntry("missing"))
                assertEquals(5L, first.size)
                assertEquals(ZipEntry.STORED, first.method)
                assertEquals(ZipEntry.DEFLATED, entries.last().method)
                val offset = it.dataOffset(first).toInt()
                assertEquals("hello", bytes.decodeToString(offset, offset + 5))
                assertEquals("hello", it.getInputStream(ZipEntry(name)).use { s -> s.readBytes().decodeToString() })
                assertEquals(42, it.getInputStream(entries.last()).use { s -> s.read() })
                KapkZipFile(file).use { other ->
                    assertFailsWith<IllegalArgumentException> { other.getInputStream(first) }
                }
            }
            assertFailsWith<IllegalStateException> { zip.entries() }
            file.writeText("broken")
            assertFailsWith<IOException> { KapkZipFile(file).close() }
        } finally {
            file.delete()
        }
    }

    @Test fun rangeAcrossHistoryWrapLeavesNextBlockUnread() {
        val encoded = byteArrayOf(0x1f, 97, 1, 0) + ByteArray(300) { -1 } +
            byteArrayOf(0, 0x50, 1, 2, 3, 4, 5)
        val size = 1 + 19 + 255 * 300 + 5
        val input = (encoded + 99.toByte()).inputStream()
        val result = ByteArray(6)
        input.readLz4Block(encoded.size, size, size - 7, result, 1, 4)
        assertContentEquals(byteArrayOf(0, 97, 97, 1, 2, 0), result)
        assertEquals(99, input.read())
        assertFailsWith<EOFException> {
            encoded.inputStream().readLz4Block(encoded.size + 1, size, 0, result)
        }
        assertFailsWith<IllegalArgumentException> {
            encoded.inputStream().readLz4Block(encoded.size, size - 1, 0, result)
        }
    }
}
