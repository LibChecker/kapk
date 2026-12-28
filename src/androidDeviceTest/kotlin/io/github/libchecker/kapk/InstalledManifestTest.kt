package io.github.libchecker.kapk

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class InstalledManifestTest {
    @Test
    fun comparesPackageAndSdkAgainstAndroidPackageManager() = runTest {
        val context = InstrumentationRegistry.getInstrumentation().context
        val app = context.packageManager.getApplicationInfo(context.packageName, 0)
        Apk.open(app.sourceDir).use { apk ->
            val manifest = apk.readManifest(ManifestQuery.Full).getOrThrow()
            assertEquals(app.packageName, manifest.identity.packageName)
            assertEquals(app.minSdkVersion, manifest.sdk?.min?.integer)
            assertEquals(app.targetSdkVersion, manifest.sdk?.target?.integer)
        }
    }
}
