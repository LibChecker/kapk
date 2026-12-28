package io.github.libchecker.kapk

import java.io.File
import kotlinx.coroutines.test.runTest
import kotlin.test.*

class FileApiTest {
    @Test fun fileAndPathShortcuts() = runTest {
        val file = File.createTempFile("kapk", ".apk")
        try {
            file.writeBytes(baseApk())
            assertEquals(Apk.identity(file.path), Apk.identity(file))
            assertEquals(Apk.inspect(file), Apk.manifest(file.path))
            assertEquals(Apk.overview(baseApk(), "fr"), Apk.overview(file, "fr"))
            assertEquals(Apk.overview(file, "fr"), Apk.overview(file.path, "fr"))
            Apk.tryOpen(file).getOrThrow().use { assertTrue(it.readManifest().isComplete) }
            file.writeBytes(flatSetBytes())
            assertEquals("kapk", Apk.withSet(file) { it.applicationLabel() }.getOrThrow())
            assertEquals("Application", Apk.withSet(file.path) { it.applicationLabel("fr") }.getOrThrow())
        } finally {
            file.delete()
        }
        assertIs<ParseResult.Failure>(Apk.tryOpen(file.path))
    }
}
