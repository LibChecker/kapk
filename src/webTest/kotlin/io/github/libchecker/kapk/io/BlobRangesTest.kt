package io.github.libchecker.kapk.io

import io.github.libchecker.kapk.Apk
import io.github.libchecker.kapk.annotatedDex
import io.github.libchecker.kapk.dexFiles
import io.github.libchecker.kapk.dexFixture
import io.github.libchecker.kapk.member
import io.github.libchecker.kapk.nativeLibraries
import io.github.libchecker.kapk.zip.Member
import io.github.libchecker.kapk.zip.ZipFixture
import io.github.libchecker.kapk.zip.patch
import kotlinx.coroutines.test.runTest
import kotlin.test.*

class BlobRangesTest {
    @Test fun slicesHandleUnalignedSizesAndDuplicateRangesInOrder() = runTest {
        val bytes = ByteArray(1025) { (it * 193).toByte() }
        withFixture(bytes) { source ->
            val blob = assertIs<RangeSource>(source)
            for (tail in 0..3) {
                val ranges = listOf(ReadRange(256, 256), ReadRange(0, 256), ReadRange(256, tail))
                val expected = bytes.copyOfRange(256, 512) + bytes.copyOf(256) + bytes.copyOfRange(256, 256 + tail)
                assertContentEquals(expected, blob.readRanges(ranges))
                assertContentEquals(bytes.copyOfRange(1, 1 + tail), blob.readAt(1, tail))
            }
            assertFailsWith<IllegalArgumentException> { blob.readRanges(listOf(ReadRange(1024, 2))) }
        }
    }

    @Test fun emptyDeflateBlocksCanPrecedeTheFirstUsefulBytes() = runTest {
        val empty = byteArrayOf(0, 0, 0, -1, -1)
        val padding = ByteArray(3000) { empty[it % 5] }
        val stream = padding + byteArrayOf(1, 3, 0, -4, -1, -1, 1, 2)
        withFixture(stream) { source ->
            val blob = assertIs<RangeSource>(source)
            var received = byteArrayOf()
            blob.inflatePrefix(0, blob.size) { received += it }
            assertContentEquals(byteArrayOf(-1, 1, 2), received)
            assertFails { blob.inflatePrefix(0, blob.size - 1) {} }
        }
    }

    @Test fun realBlobAndMemoryAgreeWithBrokenHeadersAndMixedMethods() = runTest {
        val library = Member("lib/arm64-v8a/libdemo.so".encodeToByteArray(), wide = true, flags = 8)
        val fixture = ZipFixture(
            library, member("classes.dex", annotatedDex(), true), member("classes2.dex", dexFixture()),
            member("lib/x86/libtwo.so", byteArrayOf(3)), zip64 = true,
        )
        for (bytes in listOf(fixture.bytes, fixture.bytes.patch(0, 0), fixture.bytes.patch(26, 1, 2))) {
            val expected = Apk.open(bytes).use { it.nativeLibraries() to it.dexFiles() }
            withFixture(bytes) { source ->
                Apk.openOwned(source, Apk.defaultOptions).use {
                    assertEquals(expected.first, it.nativeLibraries())
                    assertEquals(expected.second, it.dexFiles())
                }
            }
        }
    }
}
