package io.github.libchecker.kapk

import com.absinthe.libchecker.utils.elf.ElfParser
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.zip.ZipFile
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

/** Use the platform's selected stream for both readers. Never reopen a record through kapk by name. */
class StreamComparisonTest {
    @Test fun compareSelectedStreams() = runBlocking {
        val files = File(System.getProperty("kapk.marketInputs")).listFiles()!!.filter { it.extension == "apk" }
        check(files.size == 4)
        val directory = Files.createTempDirectory("kapk-stream").toFile()
        var count = 0
        var layoutFailures = 0
        var detailFailures = 0
        try {
            for (file in files.sorted()) ZipFile(file).use { zip ->
                for (entry in zip.entries().asSequence().filter { it.name.endsWith(".so") }) {
                    count++
                    val expected = try {
                        ElfParser(zip.getInputStream(entry)).use {
                            it.parseHeader()
                            it.eType to it.minPageSize
                        }
                    } catch (_: IOException) { null }
                    val actual = zip.getInputStream(entry).use {
                        Elf.layoutEvidence(it, entry.size).valueOrNull()
                    }
                    assertEquals(expected, actual?.let { it.type to (it.minDeclaredLoadAlignment?.toInt() ?: -1) }, entry.name)
                    if (actual == null) layoutFailures++

                    val reference = try {
                        ElfParser(zip.getInputStream(entry)).use {
                            Detail(it.parseNeededDependencies(), it.parseEntryPoints(), it.isSymbolTableStripped)
                        }
                    } catch (_: IOException) { null }
                    val details = zip.getInputStream(entry).use { input ->
                        Elf.withDetails(input, entry.size, temporaryDirectory = directory) { it.detail(recover = true) }
                    }
                    if (reference == null) {
                        check(details is ParseResult.Failure && details.issue.kind == IssueKind.MALFORMED) { entry.name }
                        detailFailures++
                    } else check(reference == details.valueOrNull()) { entry.name }
                }
                check(directory.listFiles()!!.isEmpty())
                println("STREAM_CHECK ${file.name} cumulative=$count layoutFailures=$layoutFailures detailFailures=$detailFailures")
            }
            assertEquals(listOf(777, 16, 18), listOf(count, layoutFailures, detailFailures))
        } finally { directory.deleteRecursively() }
    }
}
