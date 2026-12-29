package dev.kapk.sample

import io.github.libchecker.kapk.Apk
import io.github.libchecker.kapk.libdeflate.Libdeflate
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

class DecoderTest {
    @Test fun callsBundledDecoder() = runTest {
        val data = ByteArray(1 shl 21) { it.toByte() }
        val packed = ByteArrayOutputStream()
        ZipOutputStream(packed).use { zip ->
            zip.putNextEntry(ZipEntry("large"))
            zip.write(data)
        }
        val before = Libdeflate.decodedEntries
        Apk.open(packed.toByteArray()).use { archive ->
            assertContentEquals(data, archive.readEntry("large").getOrThrow())
        }
        assertEquals(1L, Libdeflate.decodedEntries - before)
    }
}
