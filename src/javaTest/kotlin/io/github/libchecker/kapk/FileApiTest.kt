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
            Apk.tryOpen(file).getOrThrow().use { assertTrue(it.readManifest().isComplete) }
        } finally {
            file.delete()
        }
        assertIs<ParseResult.Failure>(Apk.tryOpen(file.path))
    }
}
