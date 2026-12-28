package io.github.libchecker.kapk.zip

import androidx.test.platform.app.InstrumentationRegistry
import io.github.libchecker.kapk.io.FileArchiveSource
import java.util.zip.ZipFile
import kotlinx.coroutines.test.runTest
import okio.FileSystem
import okio.Path.Companion.toPath
import kotlin.test.Test

class InstalledArchiveTest {
    @Test
    fun compareInstalledTestApkWithPlatformReader() = runTest {
        val path = InstrumentationRegistry.getInstrumentation().context.applicationInfo.sourceDir
        ZipFile(path).use { reference ->
            FileArchiveSource(FileSystem.SYSTEM, path.toPath()).use { compareArchive(it, reference) }
        }
    }
}
