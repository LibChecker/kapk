package io.github.libchecker.kapk

import java.io.File
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class BundleComparison {
    @Test
    fun compareBundletoolSelection() = runTest {
        val directory = File("build/fixtures")
        val reference = File(directory, "extracted").listFiles()!!.filter { it.extension == "apk" }
        val expected = reference.map { file ->
            Apk.open(file.path).use { it.readManifest().getOrThrow().identity }
        }.toSet()
        assertEquals(3, expected.size)
        Apk.open(File(directory, "test.apks").path).use { outer ->
            val container = outer.container().getOrThrow()
            val device = DeviceSpec(35, listOf("arm64-v8a", "armeabi-v7a"), 420, listOf("fr-CA"))
            container.openSet(device).getOrThrow().use { opened ->
                assertEquals(reference.map { it.name }.toSet(), opened.paths.map { it.substringAfterLast('/') }.toSet())
                assertEquals(expected, opened.set.members.map { it.identity }.toSet())
                val lib = opened.set.nativeLibraries().getOrThrow().single()
                assertEquals("arm64-v8a", lib.abi)
                val owner = opened.set.splits.single { it.identity.splitName == lib.splitName }
                val elf = owner.archive.elf(lib.path).getOrThrow()
                assertEquals(183, elf.machine)
                assertEquals("libexample.so", elf.soname)
                assertEquals(true, elf.loadAligned16KiB)
                assertEquals(1, opened.set.dexFiles().getOrThrow().single().header.classes)
                val base = opened.set.base.archive
                assertEquals("Ldev/kapk/fixture/Example;", base.dexIndex().getOrThrow().classes!!.single())
                val id = base.readManifest().getOrThrow().application!!.label!!.reference!!
                assertEquals("Application", opened.set.resolve(id, "fr").getOrThrow()?.value?.text)
            }
        }
    }
}
