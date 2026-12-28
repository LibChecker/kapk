package io.github.libchecker.kapk.zip

import androidx.test.platform.app.InstrumentationRegistry
import io.github.libchecker.kapk.Apk
import io.github.libchecker.kapk.VerificationStatus
import io.github.libchecker.kapk.open
import io.github.libchecker.kapk.signingInfo
import io.github.libchecker.kapk.io.FileArchiveSource
import java.util.zip.ZipFile
import kotlinx.coroutines.test.runTest
import okio.FileSystem
import okio.Path.Companion.toPath
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class InstalledArchiveTest {
    @Test
    fun compareInstalledTestApkWithPlatformReader() = runTest {
        val path = InstrumentationRegistry.getInstrumentation().context.applicationInfo.sourceDir
        ZipFile(path).use { reference ->
            FileArchiveSource(FileSystem.SYSTEM, path.toPath()).use { compareArchive(it, reference) }
        }
    }

    @Test
    fun installedPackageHasStructuralSignatureEvidence() = runTest {
        val path = InstrumentationRegistry.getInstrumentation().context.applicationInfo.sourceDir
        Apk.open(path).use {
            val info = it.signingInfo().getOrThrow()
            assertTrue(info.detectedSchemes.isNotEmpty())
            assertEquals(VerificationStatus.NOT_VERIFIED, info.verification)
        }
    }
}
