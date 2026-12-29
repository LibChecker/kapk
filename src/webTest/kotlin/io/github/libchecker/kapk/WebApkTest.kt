@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.libchecker.kapk

import io.github.libchecker.kapk.io.copyBlock
import kotlinx.coroutines.test.runTest
import kotlin.test.assertContentEquals
import org.khronos.webgl.Int8Array
import org.khronos.webgl.set
import org.w3c.files.Blob
import kotlin.test.Test
import kotlin.test.assertEquals

private fun file(data: Int8Array): Blob = js("new File([data], 'test.apk')")

class WebApkTest {
    @Test fun copiesUnalignedSubrangesWithoutOverwritingGuardBytes() {
        val bytes = Int8Array(40)
        for (i in 0 until 40) bytes[i] = (i * 31).toByte()
        val view = bytes.subarray(3, 39)
        for (n in 0..31) {
            val output = ByteArray(36) { 7 }
            view.copyBlock(2, output, 3, n)
            assertContentEquals(ByteArray(36) { i ->
                if (i in 3 until 3 + n) ((i + 2) * 31).toByte() else 7
            }, output)
        }
    }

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
