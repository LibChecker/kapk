package io.github.libchecker.kapk

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.assertEquals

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
                    apk.openDex(path, header.headerOffset).getOrThrow().use { view ->
                        val query = DexAnnotationQuery(
                            owners = setOf(descriptor), types = setOf("Lkotlin/Metadata;"), elements = setOf("mv"),
                        )
                        val annotation = view.annotations(query).getOrThrow().single()
                        val version = annotation.elements.getValue("mv") as DexValue.ArrayValue
                        val expected = InstalledDexTest::class.java.getAnnotation(kotlin.Metadata::class.java)!!
                        assertEquals(expected.metadataVersion.toList(), version.values.map { (it as DexValue.IntValue).value })
                    }
                    found = true
                    break
                }
            }
            assertTrue(found)
        }
    }
}
