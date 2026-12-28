package io.github.libchecker.kapk.js

import io.github.libchecker.kapk.baseApk
import io.github.libchecker.kapk.canadaApk
import io.github.libchecker.kapk.member
import io.github.libchecker.kapk.zip.ZipFixture
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.await
import kotlinx.coroutines.test.runTest
import org.khronos.webgl.Int8Array
import org.khronos.webgl.Uint8Array

class JsApiTest {
    @Test
    fun readsManifestStringsAndBytesThroughExportedPromises() = runTest {
        val bytes = baseApk().unsafeCast<Int8Array>()
        val archive = openBytes(Uint8Array(bytes.buffer, bytes.byteOffset, bytes.length)).await()
        try {
            val basic = archive.readManifest().await()
            assertEquals("8589934634", basic.versionCode)
            assertEquals("dev.kapk.fixture", basic.packageName)
            assertNull(basic.permissions)
            assertEquals(5, archive.readManifest(true).await().components!!.size)
            assertEquals("Application", archive.resolveString(basic.labelId!!, "fr").await())
            assertEquals(setOf("fr", "zh-Hant"), archive.locales().await().toSet())
            val manifest = archive.entries().await().single { it.name == "AndroidManifest.xml" }
            assertEquals(manifest.size, archive.readEntry(manifest.name!!).await().length.toString())
            assertTrue(archive.dexFiles().await().isEmpty())
            assertEquals("NOT_VERIFIED", archive.signingInfo().await().verification)
            assertFails { archive.readEntry("missing").await() }
        } finally {
            archive.close()
        }
        archive.close()
        assertFails { archive.readManifest().await() }
    }

    @Test
    fun closesSelectedMembersWithParent() = runTest {
        val zip = ZipFixture(member("base.apk", baseApk()), member("split_ca.apk", canadaApk()))
        val bytes = zip.bytes.unsafeCast<Int8Array>()
        val outer = openBytes(Uint8Array(bytes.buffer, bytes.byteOffset, bytes.length)).await()
        val set = outer.openSet().await()
        assertEquals("Titre", set.resolveString(0x7f020003, "fr-CA").await())
        assertEquals("config.fr_rCA", set.splits.single().readManifest().await().splitName)
        outer.close()
        assertFails { set.base.readManifest().await() }
        set.close()
    }
}
