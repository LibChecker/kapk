package io.github.libchecker.kapk

import android.os.Debug
import android.os.SystemClock
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import com.absinthe.libchecker.compat.ZipFileCompat
import com.absinthe.libchecker.utils.apk.ApkSignatureSchemeDetector
import com.absinthe.libchecker.utils.apk.locale.LocaleResourceTable
import com.absinthe.libchecker.utils.manifest.FullManifestReader
import com.absinthe.libchecker.utils.manifest.HiddenPermissionsReader
import com.absinthe.libchecker.utils.manifest.StaticLibraryReader
import com.absinthe.libchecker.utils.manifest.ManifestReader as LegacyManifest
import com.absinthe.libchecker.utils.manifest.readArchiveManifest
import com.absinthe.libchecker.utils.manifest.readManifestBytes
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

/** Opt-in instrumentation only. The production artifact never depends on the reference code. */
class ReaderComparison {
    private val context get() = InstrumentationRegistry.getInstrumentation().context
    private val tag = "KapkCompare"

    @Test
    fun compareReaders() = runBlocking<Unit> {
        val inputs = corpus() + mapOf(
            "fixture" to baseApk(), "modern" to modernApk(), "split" to canadaApk(),
            "manifest-declarations" to declarationsApk(), "manifest-overlay" to overlayApk(),
        )
        for ((name, data) in inputs) {
            val file = File(context.cacheDir, "$name.apk")
            try {
                file.writeBytes(data)
                parity(file)
            } finally {
                file.delete()
            }
        }
        val installed = File(context.applicationInfo.sourceDir)
        parity(installed)
        val many = File(context.cacheDir, "many.apk")
        try {
            val manifest = Apk.open(baseApk()).use { it.readEntry("AndroidManifest.xml").getOrThrow() }
            ZipOutputStream(many.outputStream().buffered()).use { out ->
                out.putNextEntry(ZipEntry("AndroidManifest.xml"))
                out.write(manifest)
                repeat(4096) {
                    out.putNextEntry(ZipEntry("assets/paths/item-$it").apply {
                        method = ZipEntry.STORED
                        size = 0
                        crc = 0
                    })
                }
            }
            parity(many)
            Log.i(tag, "parity=${inputs.size + 2} installedBytes=${installed.length()} manyBytes=${many.length()}")
            compare("installed", installed)
            compare("4097", many)
            val status = File("/proc/self/status").readLines().firstOrNull { it.startsWith("VmHWM:") }
            Log.i(tag, "process peak $status pssKiB=${Debug.getPss()}")
        } finally {
            many.delete()
        }
    }

    private suspend fun parity(file: File) {
        val legacy = LegacyManifest.getApkIdentity(readArchiveManifest(file))
        val full = FullManifestReader.readChecked(file)
        Apk.open(file.path).use { apk ->
            val actual = apk.readManifest(ManifestQuery.Full).getOrThrow()
            assertEquals(legacy["package"], actual.identity.packageName)
            assertEquals(legacy["split"], actual.identity.splitName)
            val code = legacy["versionCode"]?.toLong()
            if (code != null) {
                val high = legacy["versionCodeMajor"]?.toLong() ?: 0
                assertEquals((high shl 32) or (code and 0xffffffffL), actual.identity.versionCode)
            }
            assertEquals(full.permissionList, actual.permissions!!.map { it.name })
            assertEquals(full.properties["overlay"] == true, actual.overlay != null)
            // The legacy flat map keeps only the last overlay attribute. Request the
            // target alone and compare against the typed node, not that lossy map.
            if (actual.overlay != null) {
                val target = LegacyManifest.getManifestProperties(file, arrayOf("targetPackage"))
                assertEquals(target["targetPackage"], actual.overlay.targetPackage)
            }
            assertEquals(full.properties["sharedUserId"], actual.sharedUserId)
            assertEquals(full.properties["compileSdkVersion"]?.toString()?.toIntOrNull(), actual.compileSdkVersion)
            assertEquals(
                HiddenPermissionsReader.getHiddenPermissions(file),
                actual.permissions.mapNotNull { p -> p.maxSdk?.let { p.name to it } }.toMap(),
            )
            assertEquals(
                StaticLibraryReader.getStaticLibrary(file).mapValues { it.value.version to it.value.certDigest },
                actual.staticLibraries!!.associate { it.name to (it.version to it.certDigest) },
            )
            val components = actual.components!!
            fun names(vararg kinds: ComponentKind) = components.filter { it.kind in kinds }.map { it.name }
            assertEquals(full.activities, names(ComponentKind.ACTIVITY, ComponentKind.ALIAS))
            assertEquals(full.services, names(ComponentKind.SERVICE))
            assertEquals(full.receivers, names(ComponentKind.RECEIVER))
            assertEquals(full.providers, names(ComponentKind.PROVIDER))
            val oldComponents = full.declaredActivities + full.declaredServices + full.declaredReceivers + full.declaredProviders
            for (previous in oldComponents) {
                val component = components.single { it.name == previous.name }
                assertEquals(previous.icon, component.icon?.reference ?: 0)
                assertEquals(previous.enabled?.data, component.enabledValue?.data)
                assertEquals(previous.exported?.data, component.exportedValue?.data)
                assertEquals(previous.hasIntentFilter, component.intentFilters!!.any {
                    component.kind == ComponentKind.SERVICE || it.actions.isNotEmpty()
                })
            }
            for ((key, old) in full.metadata) {
                val metadata = actual.applicationMetadata!!.last { it.name == key }
                assertEquals(old.resourceId, metadata.resourceId != null)
                assertEquals(old.value.type, metadata.effectiveValue!!.type)
                if (old.value.type == 3) assertEquals(old.value.toString(), metadata.effectiveValue!!.text)
                else assertEquals(old.value.data, metadata.effectiveValue!!.data)
            }
            val schemes = apk.signingInfo().getOrThrow().detectedSchemes.map { it.name }.toSet()
            assertEquals(ApkSignatureSchemeDetector.detect(file).map { it.replace(".", "") }.toSet(), schemes)
            ZipFileCompat(file).use { zip ->
                val entries = zip.getZipEntries().asSequence().toList()
                assertEquals(entries.map { it.name }, apk.zip.index().entries.map { it.name })
                zip.getEntry("resources.arsc")?.let { entry ->
                    val table = zip.getInputStream(entry).use { it.readBytes() }
                    val expected = LocaleResourceTable.read(table, null).locales
                    assertEquals(expected, apk.resources.locales().getOrThrow())
                }
            }
        }
    }

    private suspend fun compare(label: String, file: File) {
        val options = ApkOptions(selective = true)
        val query = ManifestQuery.Identity
        measure("$label/open", {
            LegacyManifest.getApkIdentity(readArchiveManifest(file))["package"]
        }, {
            Apk.open(file.path, options).use { it.readManifest(query).getOrThrow().identity.packageName }
        })
        Apk.open(file.path).use { apk ->
            ZipFileCompat(file).use { zip ->
                val entry = zip.getEntry("AndroidManifest.xml")!!
                val index = apk.zip.index()
                measure("$label/reuse", {
                    val bytes = zip.getInputStream(entry).use { readManifestBytes(it, entry.size) }
                    LegacyManifest.getApkIdentity(bytes)["package"]
                }, {
                    apk.readManifest(query).getOrThrow().identity.packageName
                })
                check(index === apk.zip.index())
                Log.i(tag, "$label entries=${index.entries.size} input=${apk.options.inputBytes - apk.session.budget.inputLeft} " +
                    "inflated=${apk.options.outputBytes - apk.session.budget.outputLeft}")
            }
        }
    }

    private suspend fun measure(label: String, legacy: suspend () -> String?, kapk: suspend () -> String?) {
        val expected = requireNotNull(legacy())
        repeat(15) { check(legacy() == expected && kapk() == expected) }
        val times = Array(2) { mutableListOf<Long>() }
        val allocations = Array(2) { mutableListOf<Long>() }
        val heap = LongArray(2)
        val runtime = Runtime.getRuntime()
        fun allocated() = Debug.getRuntimeStat("art.gc.bytes-allocated").toLong()
        repeat(61) { round ->
            for (side in 0..1) {
                val index = (round + side) % 2
                val read = if (index == 0) legacy else kapk
                val before = allocated()
                val start = SystemClock.elapsedRealtimeNanos()
                val result = read()
                val elapsed = SystemClock.elapsedRealtimeNanos() - start
                val delta = allocated() - before
                check(result == expected)
                heap[index] = maxOf(heap[index], runtime.totalMemory() - runtime.freeMemory())
                times[index].add(elapsed)
                allocations[index].add(delta)
            }
        }
        for (i in 0..1) {
            val ns = times[i].sorted()
            val bytes = allocations[i].sorted()
            Log.i(tag, "$label ${if (i == 0) "LC" else "kapk"} n=61 p50us=${ns[30] / 1000} " +
                "p95us=${ns[57] / 1000} medianAlloc=${bytes[30]} sampledHeap=${heap[i]}")
        }
    }
}
