package io.github.libchecker.kapk.zip

import io.github.libchecker.kapk.io.FileArchiveSource
import io.github.libchecker.kapk.io.ReadBudget
import io.github.libchecker.kapk.io.ReadSession
import java.io.File
import java.util.zip.ZipEntry as JavaEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.test.runTest
import okio.FileSystem
import okio.Path.Companion.toPath
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LargeZipTest {
    @Test
    fun readsZip64WhenOnlyTheCountOverflows() = runTest {
        val file = File.createTempFile("kapk-count", ".zip")
        try {
            ZipOutputStream(file.outputStream().buffered()).use { out ->
                repeat(65536) { ordinal ->
                    out.putNextEntry(JavaEntry("assets/$ordinal").apply {
                        method = JavaEntry.STORED
                        size = 0
                        crc = 0
                    })
                    out.closeEntry()
                }
            }
            FileArchiveSource(FileSystem.SYSTEM, file.path.toPath()).use { source ->
                ReadSession(source, ReadBudget(source.size, 0)).use { session ->
                    val zip = ZipArchive.open(session.root)
                    assertTrue(zip.directory.zip64)
                    val index = zip.index()
                    assertEquals(65536, index.entries.size)
                    assertEquals(65535, index.find("assets/65535")?.ordinal)
                }
            }
        } finally {
            file.delete()
        }
    }
}
