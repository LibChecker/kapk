package io.github.libchecker.kapk

import io.github.libchecker.kapk.zip.*
import java.io.IOException
import kotlinx.coroutines.test.runTest
import kotlin.test.*

class EntryInputStreamTest {
    @Test fun deflatedReadsChargeOnceAndVerifyOnlyAtEof() = runTest {
        val data = ByteArray(8193) { it.toByte() }
        val fixture = ZipFixture(member("x", data, true))
        Apk.open(fixture.bytes, ApkOptions(outputBytes = 8192)).use { apk ->
            val entry = apk.entries().getOrThrow().single()
            apk.openInputStream(entry).use { input ->
                assertEquals(0, input.available())
                assertEquals(0, input.read(byteArrayOf()))
                assertEquals(8192L, apk.session.budget.outputLeft)
                assertEquals(0, input.read())
                assertEquals(8191, input.available())
                assertEquals(0L, apk.session.budget.outputLeft)
                assertEquals(8191L, input.skip(8191))
                repeat(2) {
                    val error = assertFailsWith<IOException> { input.read() }
                    assertEquals(IssueKind.BUDGET, assertIs<ApkException>(error.cause).issue.kind)
                }
            }
        }
        val bad = fixture.bytes.patch(14, 0).patch(fixture.central + 16, 0)
        Apk.open(bad).use { apk ->
            val entry = apk.entries().getOrThrow().single()
            apk.openInputStream(entry).use { assertEquals(0, it.read()) }
            apk.openInputStream(entry).use { input ->
                assertEquals(data.size.toLong(), input.skip(data.size.toLong()))
                val error = assertFailsWith<IOException> { input.read() }
                assertEquals(IssueKind.INTEGRITY, assertIs<ApkException>(error.cause).issue.kind)
            }
        }
    }

    @Test fun borrowedStreamsStillUseTheCustomSourceLimit() = runTest {
        val data = ByteArray(127) { it.toByte() }
        val bytes = ZipFixture(member("x", data, true)).bytes
        val source = object : RandomAccessSource {
            override val size = bytes.size.toLong()
            override suspend fun readAt(offset: Long, count: Int): ByteArray {
                kotlinx.coroutines.yield()
                return bytes.copyOfRange(offset.toInt(), offset.toInt() + count)
            }
        }
        Apk.borrow(source, ApkOptions(maxBufferBytes = 1)).use { apk ->
            apk.openInputStream(apk.entries().getOrThrow().single()).use { stream ->
                val error = assertFailsWith<IOException> { stream.read() }
                assertEquals(IssueKind.BUDGET, assertIs<ApkException>(error.cause).issue.kind)
            }
        }
        Apk.borrow(source).use { apk ->
            apk.openInputStream(apk.entries().getOrThrow().single()).use { stream ->
                assertContentEquals(data, stream.readBytes())
            }
        }
    }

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
