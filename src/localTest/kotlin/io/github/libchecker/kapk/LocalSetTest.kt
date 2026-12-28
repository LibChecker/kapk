package io.github.libchecker.kapk

import kotlinx.coroutines.test.runTest
import okio.FileSystem
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

class LocalSetTest {
    @Test fun overviewByPathMatchesTheByteArray() = runTest {
        val fs = FileSystem.SYSTEM
        val file = FileSystem.SYSTEM_TEMPORARY_DIRECTORY / ("kapk-" + Random.nextLong() + ".apk")
        fs.write(file, mustCreate = true) { write(baseApk()) }
        try {
            assertEquals(Apk.overview(baseApk(), "fr"), Apk.overview(file.toString(), "fr"))
        } finally {
            fs.delete(file)
        }
    }

    @Test fun opensASetByPath() = runTest {
        val fs = FileSystem.SYSTEM
        val file = FileSystem.SYSTEM_TEMPORARY_DIRECTORY / ("kapk-" + Random.nextLong() + ".apks")
        fs.write(file, mustCreate = true) { write(flatSetBytes()) }
        try {
            assertEquals("Titre", Apk.withSet(file.toString()) {
                it.resources.resolveString(0x7f020003, "fr-CA")
            }.getOrThrow())
        } finally {
            fs.delete(file)
        }
    }
}
