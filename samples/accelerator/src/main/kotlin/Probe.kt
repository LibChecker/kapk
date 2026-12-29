package dev.kapk.probe

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import io.github.libchecker.kapk.*
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking

/** A standalone consumer. No direct reference to the provider, JNI class or discovery internals. */
class Probe : Instrumentation() {
    private lateinit var args: Bundle

    override fun onCreate(arguments: Bundle?) {
        args = arguments ?: Bundle()
        start()
    }

    override fun onStart() {
        val result = Bundle()
        try {
            runBlocking {
                val enabled = args.getString("enabled") == "true"
                smoke(enabled)
                result.putString("verified", "decoded=${decoded()}")
            }
            finish(Activity.RESULT_OK, result)
        } catch (t: Throwable) {
            result.putString("failure", t.stackTraceToString().take(4000))
            finish(Activity.RESULT_CANCELED, result)
        }
    }

    private suspend fun smoke(enabled: Boolean) {
        val data = ByteArray(2 shl 20) { (it * 31).toByte() }
        val buffer = ByteArrayOutputStream()
        ZipOutputStream(buffer).use {
            it.putNextEntry(ZipEntry("payload"))
            it.write(data)
        }
        val bytes = buffer.toByteArray()
        check(decoded() == 0L)
        Apk.open(bytes, ApkOptions(maxBufferBytes = data.size)).use {
            check(it.readEntry("payload").getOrThrow().contentEquals(data))
        }
        Apk.open(bytes, ApkOptions(outputBytes = 1024)).use {
            check(it.readEntry("payload").issues.single().kind == IssueKind.BUDGET)
        }
        Apk.open(bytes).use {
            val entry = it.entry("payload").getOrThrow()!!
            it.openInputStream(entry).use { input -> check(input.read() == 0) }
            check(decoded() == 0L)
            repeat(2) { _ -> check(it.readEntry(entry).getOrThrow().contentEquals(data)) }
            check(decoded() == if (enabled) 2L else 0L)
        }
    }
}
