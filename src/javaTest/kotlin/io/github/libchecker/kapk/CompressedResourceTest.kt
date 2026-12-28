package io.github.libchecker.kapk

import io.github.libchecker.kapk.binary.fixtureEntry
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class CompressedResourceTest {
    @Test
    fun inflatesTheTableOnceAndEnforcesItsBufferLimit() = runTest {
        val table = fixtureEntry("resources.arsc")
        val buffer = ByteArrayOutputStream()
        ZipOutputStream(buffer).use {
            it.putNextEntry(ZipEntry("resources.arsc"))
            it.write(table)
        }
        val bytes = buffer.toByteArray()
        Apk.open(bytes, ApkOptions(outputBytes = table.size.toLong())).use {
            assertEquals(setOf("fr", "zh-Hant"), it.resources.locales().getOrThrow())
            assertEquals("kapk", it.resources.resolveString(0x7f020002).getOrThrow())
            assertEquals(0L, it.session.budget.outputLeft)
        }
        Apk.open(bytes, ApkOptions(maxBufferBytes = table.size - 1)).use {
            assertEquals(IssueKind.BUDGET, assertIs<ParseResult.Failure>(it.resources.locales()).issue.kind)
        }
    }
}
