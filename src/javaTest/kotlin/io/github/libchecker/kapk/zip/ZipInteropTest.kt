package io.github.libchecker.kapk.zip

import io.github.libchecker.kapk.io.ArchiveSource
import io.github.libchecker.kapk.io.FileArchiveSource
import io.github.libchecker.kapk.io.ReadBudget
import io.github.libchecker.kapk.io.ReadSession
import java.io.File
import java.util.zip.ZipEntry as JavaEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.test.runTest
import okio.FileSystem
import okio.Path.Companion.toPath
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

internal suspend fun compareArchive(source: ArchiveSource, reference: ZipFile) {
    val expected = reference.entries().toList()
    val budget = ReadBudget(source.size * 8, expected.sumOf { it.size })
    ReadSession(source, budget).use { session ->
        val zip = ZipArchive.open(session.root)
        val entries = zip.index().entries
        assertEquals(expected.map { it.name }, entries.map { it.name })
        for (entry in entries) {
            val other = expected[entry.ordinal]
            assertEquals(other.size, entry.size)
            assertEquals(other.compressedSize, entry.compressedSize)
            assertEquals(other.crc, entry.crc32)
            assertEquals(other.method, entry.method)
            reference.getInputStream(other).use { stream ->
                val input = java.io.DataInputStream(stream)
                zip.readTo(entry) { bytes ->
                    val buffer = ByteArray(bytes.size)
                    input.readFully(buffer)
                    assertContentEquals(buffer, bytes)
                }
                assertEquals(-1, input.read())
            }
        }
    }
}

class ZipInteropTest {
    @Test
    fun readsZipOutputStreamDescriptorsAndUtf8Paths() = runTest {
        val file = File.createTempFile("kapk", ".zip")
        try {
            ZipOutputStream(file.outputStream()).use { out ->
                for (name in listOf("AndroidManifest.xml", "assets/\u03bb.txt", "classes.dex")) {
                    out.putNextEntry(JavaEntry(name))
                    out.write(ByteArray(65537) { (it * 5).toByte() })
                    out.closeEntry()
                }
            }
            ZipFile(file).use { reference ->
                FileArchiveSource(FileSystem.SYSTEM, file.path.toPath()).use { compareArchive(it, reference) }
            }
        } finally {
            file.delete()
        }
    }
}
