package io.github.libchecker.kapk

import io.github.libchecker.kapk.zip.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.*

class ApkEntryReaderTest {
    @Test fun cancelledHandoffInvalidatesCursor() = runTest {
        Apk.open(ZipFixture(Member(byteArrayOf(65))).bytes).use { apk ->
            apk.withEntryReader(apk.entries().getOrThrow().single()) { reader ->
                val pending = async(start = CoroutineStart.UNDISPATCHED) { reader.read(ByteArray(1)) }
                launch { pending.cancel() }
                pending.join()
                assertTrue(pending.isCancelled)
                assertFailsWith<IllegalStateException> { reader.read(ByteArray(1)) }
            }
        }
    }

    @Test fun pullAcrossBlocksAndStopWithoutDraining() = runTest {
        val payload = ByteArray(50000) { it.toByte() }
        val bytes = ZipFixture(member("x", payload), member("x", payload, true)).bytes
        Apk.open(bytes, ApkOptions(maxBufferBytes = 1)).use { apk ->
            assertEquals(IssueKind.AMBIGUOUS, apk.entry("x").issues.single().kind)
            for (entry in apk.entries().getOrThrow()) {
                val result = ByteArray(payload.size + 2)
                val expired = apk.withEntryReader(entry) { reader ->
                    assertEquals(0, reader.read(result, result.size, 0))
                    var at = 1
                    while (true) {
                        val count = reader.read(result, at, minOf(377, result.size - at))
                        if (count == -1) break
                        at += count
                    }
                    assertEquals(-1, reader.read(result))
                    assertEquals(payload.size + 1, at)
                    reader
                }
                assertContentEquals(payload, result.copyOfRange(1, result.lastIndex))
                assertFailsWith<IllegalStateException> { expired.read(result) }
            }
        }
        Apk.open(bytes, ApkOptions(outputBytes = 8192)).use { apk ->
            val entry = apk.entries().getOrThrow().last()
            apk.withEntryReader(entry) { assertEquals(1, it.read(ByteArray(1))) }
            val failure = assertFailsWith<ApkException> {
                val buffer = ByteArray(4096)
                apk.withEntryReader(entry) { while (it.read(buffer) != -1) {} }
            }
            assertEquals(IssueKind.BUDGET, failure.issue.kind)
        }
    }

    @Test fun crcOnlyAtEofAndCancellationPropagates() = runTest {
        val fixture = ZipFixture(Member(byteArrayOf(65), method = 8))
        val bytes = fixture.bytes.patch(14, 0).patch(fixture.central + 16, 0)
        Apk.open(bytes).use { apk ->
            val entry = apk.entries().getOrThrow().single()
            val target = ByteArray(8)
            assertFailsWith<CancellationException> {
                apk.withEntryReader(entry) {
                    assertTrue(it.read(target) > 0)
                    throw CancellationException("stop")
                }
            }
            val error = assertFailsWith<ApkException> {
                apk.withEntryReader(entry) { while (it.read(target) != -1) {} }
            }
            assertEquals(IssueKind.INTEGRITY, error.issue.kind)
        }
    }

    @Test fun fallbackNamesPreserveIdentityAndUnicodeOffsets() = runTest {
        val path = "lib/arm64-v8a/lib库.so"
        val unicode = path.encodeToByteArray()
        val extra = u16(0x7075) + u16(5 + unicode.size) + byteArrayOf(1) + u32(0x3610a686) + unicode
        val raw = byteArrayOf(0xe9.toByte())
        val bytes = ZipFixture(Member(raw), Member("hello".encodeToByteArray(), extra = extra, wide = true)).bytes
        Apk.open(bytes, ApkOptions(selective = true)).use { apk ->
            val entry = apk.entry(path).getOrThrow()!!
            assertEquals(path, entry.nameOrElse { error("unexpected fallback") })
            val start = apk.dataOffset(entry).getOrThrow().toInt()
            assertEquals("hello", bytes.decodeToString(start, start + 5))
            val legacy = apk.entries().getOrThrow().first()
            assertEquals("é", legacy.nameOrElse { it.fill(0); "é" })
            assertNull(legacy.name)
            assertContentEquals(raw, legacy.rawName())
            assertEquals("hello", apk.readEntry(legacy).getOrThrow().decodeToString())
        }
    }
}
