@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.libchecker.kapk

import kotlinx.coroutines.test.runTest
import org.khronos.webgl.Int8Array
import org.khronos.webgl.set
import org.w3c.files.Blob
import kotlin.test.Test
import kotlin.test.assertEquals

private fun file(data: Int8Array): Blob = js("new File([data], 'test.apk')")

class WebApkTest {
    @Test
    fun scopesNestedBrowserFiles() = runTest {
        val bytes = flatSetBytes()
        val data = Int8Array(bytes.size)
        for (i in bytes.indices) data[i] = bytes[i]
        assertEquals("Application", Apk.withSet(file(data)) { it.applicationLabel("fr") }.getOrThrow())
    }

    @Test
    fun opensBrowserFileAsBlob() = runTest {
        val bytes = baseApk()
        val data = Int8Array(bytes.size)
        for (i in bytes.indices) data[i] = bytes[i]
        assertEquals(Apk.identity(bytes), Apk.identity(file(data)))
        assertEquals(Apk.inspect(bytes), Apk.manifest(file(data)))
        assertEquals(Apk.overview(bytes, "fr"), Apk.overview(file(data), "fr"))
        Apk.open(file(data)).use { apk ->
            val manifest = apk.readManifest().getOrThrow()
            assertEquals("dev.kapk.fixture", manifest.identity.packageName)
        }
    }
}
