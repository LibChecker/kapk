package io.github.libchecker.kapk

import io.github.libchecker.kapk.zip.ZipFixture
import io.github.libchecker.kapk.zip.patch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ElfTest {
    @Test
    fun armElf32AndAarch64Elf64MatchLlvmReadelf() = runTest {
        val arm = Elf.read(elf32Fixture()).getOrThrow()
        val arm64 = Elf.read(elf64Fixture()).getOrThrow()
        assertEquals(32, arm.bits)
        assertEquals(40, arm.machine)
        assertEquals(false, arm.loadAligned16KiB)
        assertEquals(64, arm64.bits)
        assertEquals(183, arm64.machine)
        assertEquals(true, arm64.loadAligned16KiB)
        assertEquals("1069100599d4d9ffba414886e712f3b5d89dc10f", arm.buildId)
        assertEquals("00e1fa01eb5bf5c8894217d55c215d8a7258b588", arm64.buildId)
        for (elf in listOf(arm, arm64)) {
            assertEquals(3, elf.type)
            assertEquals("libexample.so", elf.soname)
            assertEquals(listOf("libdl.so", "libc.so"), elf.needed)
            assertEquals(3, elf.loads.size)
            assertTrue(elf.littleEndian)
        }
    }

    @Test
    fun keepsZipAndElfAlignmentIndependent() = runTest {
        val f = ZipFixture(
            member("lib/armeabi-v7a/libexample.so", elf32Fixture(), true),
            member("lib/arm64-v8a/libexample.so", elf64Fixture()),
        )
        Apk.open(f.bytes).use {
            val libs = it.nativeLibraries().getOrThrow()
            assertEquals(false, libs.last().zipAligned16KiB)
            assertEquals(true, it.elf(libs.last().path).getOrThrow().loadAligned16KiB)
            assertEquals(32, it.elf(libs.first().path).getOrThrow().bits)
        }
    }

    @Test
    fun readsBigEndianLoadHeaderAndChecksAddressCongruence() = runTest {
        val data = ByteArray(84)
        fun be(at: Int, value: Int, length: Int = 4) {
            repeat(length) { data[at + it] = (value ushr (8 * (length - 1 - it))).toByte() }
        }
        "7f454c46010201".hexToByteArray().copyInto(data)
        be(16, 3, 2)
        be(18, 8, 2)
        be(20, 1)
        be(28, 52)
        be(40, 52, 2)
        be(42, 32, 2)
        be(44, 1, 2)
        be(52, 1)
        be(68, 84)
        be(72, 84)
        be(80, 16384)
        val info = Elf.read(data).getOrThrow()
        assertFalse(info.littleEndian)
        assertEquals(true, info.loadAligned16KiB)
        be(60, 4096)
        assertEquals(false, Elf.read(data).getOrThrow().loadAligned16KiB)
    }

    @Test
    fun rejectsTruncatedAndOverlappingOutOfRangeSegments() = runTest {
        val bytes = elf64Fixture()
        for (bad in listOf(
            bytes.copyOf(20), bytes.patch(32, -1, 8), bytes.patch(54, 1, 2),
            bytes.patch(120 + 32, 999999, 8), bytes.patch(120 + 48, 17, 8),
            bytes.patch(0x3f0 + 8, 99999, 8), bytes.patch(0x238 + 4, 999999),
        )) assertIs<ParseResult.Failure>(Elf.read(bad))
    }
}
