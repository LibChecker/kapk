package dev.kapk.sample

import io.github.libchecker.kapk.*
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.test.runTest
import kotlin.test.*

private fun zip(vararg entries: Pair<String, ByteArray>): ByteArray {
    val output = ByteArrayOutputStream()
    ZipOutputStream(output).use { zip ->
        for ((name, bytes) in entries) {
            zip.putNextEntry(ZipEntry(name))
            zip.write(bytes)
            zip.closeEntry()
        }
    }
    return output.toByteArray()
}

class ConsumerTest {
    @Test fun archiveAndResults() = runTest {
        val bytes = baseApk()
        val app = summary(bytes, "fr").getOrThrow()
        assertEquals("dev.kapk.fixture", app.packageName)
        assertEquals("Application", app.label)
        val info = overview(bytes, "fr").getOrThrow()
        assertEquals(app.label, info.applicationLabel)
        assertEquals(app.packageName, info.identity.packageName)
        assertEquals(3, info.entryCount)
        assertEquals(2, app.permissions.size)
        assertEquals(app.packageName, Apk.identity(bytes).getOrThrow().packageName)
        assertIs<ParseResult.Failure>(summary(byteArrayOf(), "fr"))
        Apk.open(bytes).use { apk ->
            val full = apk.readManifest(ManifestQuery.Full).getOrThrow()
            val resources: ResourceResolver = apk.resources
            assertEquals(app.label, resources.resolveString(full.application?.label, "fr").getOrThrow())
            assertEquals("res/xml/icon.xml", apk.applicationIconPath().getOrThrow())
            assertTrue(apk.containsEntry("AndroidManifest.xml").getOrThrow())
            assertNull(streamDex(apk) { fail() })
        }
    }

    @Test fun streamAndScanOneArchive() = runTest {
        val bytes = annotatedDex()
        Apk.open(zip("classes.dex" to bytes)).use { apk ->
            val output = ByteArrayOutputStream()
            assertNotNull(streamDex(apk) { output.write(it) })
            assertContentEquals(bytes, output.toByteArray())
            val hits = evidence(apk).getOrThrow().files.single().result
            assertEquals("Ldev/kapk/fixture/Calls;", hits.matches.getValue("loader").owner)
            assertEquals(3, hits.strings.size)
            assertEquals(setOf("mv"), hits.annotations.single().elements.keys)
            assertTrue(apk.hasClass("dev.kapk.fixture.Calls").getOrThrow())
            apk.openDex().getOrThrow().use { assertEquals(3, callers(it).size) }
        }
    }

    @Test fun desktopParallelScan() = runTest {
        val bytes = zip("classes.dex" to annotatedDex(), "classes2.dex" to annotatedDex())
        Apk.open(bytes).use { apk ->
            val plan = dexScanQuery { stringPrefix("~~R8") }
            assertEquals(apk.scanDex(plan), apk.scanDexParallel(plan))
            assertEquals(2, apk.scanDexParallel { stringPrefix("~~R8") }.getOrThrow().files.size)
        }
    }

    @Test fun splitResolutionAndFileOverloads() = runTest {
        val bytes = zip("base.apk" to baseApk(), "split_ca.apk" to canadaApk())
        assertTrue(libraries(bytes).getOrThrow().isEmpty())
        val file = File.createTempFile("consumer-", ".apks")
        try {
            file.writeBytes(bytes)
            val value = Apk.withSet(file) { it.resources.resolve(0x7f020003, "fr-CA") }.getOrThrow()
            assertEquals("config.fr_rCA", value?.splitName)
            assertEquals("Titre", value?.value?.text)
            assertEquals("Application", Apk.withSet(file.path) { it.applicationLabel("fr") }.getOrThrow())
        } finally {
            file.delete()
        }
    }
}
