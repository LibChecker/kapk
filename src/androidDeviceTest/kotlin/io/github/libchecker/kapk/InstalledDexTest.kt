package io.github.libchecker.kapk

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertTrue

class InstalledDexTest {
    @Test
    fun findsTheTestClassInInstalledDex() = runTest {
        val context = InstrumentationRegistry.getInstrumentation().context
        Apk.open(context.applicationInfo.sourceDir).use { apk ->
            val files = apk.dexFiles().getOrThrow()
            assertTrue(files.isNotEmpty())
            val descriptor = "L" + InstalledDexTest::class.java.name.replace('.', '/') + ";"
            var found = false
            for ((path, header) in files) {
                if (descriptor in apk.dexIndex(path, headerOffset = header.headerOffset).getOrThrow().classes!!) {
                    found = true
                    break
                }
            }
            assertTrue(found)
        }
    }
}
