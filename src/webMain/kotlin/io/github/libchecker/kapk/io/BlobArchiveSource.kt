@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.libchecker.kapk.io

import kotlin.js.JsAny
import kotlin.js.Promise
import kotlinx.coroutines.await
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.khronos.webgl.Int8Array
import org.khronos.webgl.get
import org.w3c.files.Blob

// The generated Blob.slice binding uses Int offsets. Keep ranges above 2 GiB intact.
private fun slice(blob: Blob, start: Double, end: Double): Blob = js("blob.slice(start, end)")
private fun sizeOf(blob: Blob): Double = js("blob.size")
private fun bytes(blob: Blob): Promise<Int8Array> =
    js("blob.arrayBuffer().then(buffer => new Int8Array(buffer))")

private fun inflater(blob: Blob): JsAny? = js("""(() => {
    let decoder;
    try { decoder = new DecompressionStream('deflate-raw'); }
    catch (error) { return null; }
    return blob.stream().pipeThrough(decoder).getReader();
})()""")

private fun next(reader: JsAny): Promise<Int8Array?> =
    js("reader.read().then(r => r.done ? null : new Int8Array(r.value.buffer, r.value.byteOffset, r.value.byteLength))")

private fun cancel(reader: JsAny): Unit = js("reader.cancel().catch(() => {})")

internal class BlobArchiveSource(private val blob: Blob) : ArchiveSource {
    private var closed = false
    override val size = sizeOf(blob).also {
        require(it in 0.0..9007199254740991.0 && it % 1.0 == 0.0)
    }.toLong()

    private suspend fun range(offset: Long, count: Int): Blob {
        check(!closed)
        checkRange(size, offset, count)
        currentCoroutineContext().ensureActive()
        return slice(blob, offset.toDouble(), (offset + count).toDouble())
    }

    override suspend fun readAt(offset: Long, count: Int): ByteArray {
        val data = bytes(range(offset, count)).await()
        check(data.length == count)
        return ByteArray(count) { data[it] }
    }

    override suspend fun inflate(offset: Long, count: Int, maxOutput: Int): ByteArray {
        require(maxOutput >= 0)
        val reader = inflater(range(offset, count))
            ?: throw UnsupportedOperationException("DecompressionStream lacks deflate-raw support")
        val chunks = mutableListOf<Int8Array>()
        var total = 0
        try {
            while (true) {
                currentCoroutineContext().ensureActive()
                val chunk = next(reader).await() ?: break
                if (chunk.length > maxOutput - total) throw OutputLimitExceeded()
                chunks.add(chunk)
                total += chunk.length
            }
        } finally {
            cancel(reader)
        }
        val output = ByteArray(total)
        var position = 0
        for (chunk in chunks) {
            currentCoroutineContext().ensureActive()
            for (i in 0 until chunk.length) output[position++] = chunk[i]
        }
        return output
    }

    override fun close() {
        closed = true
    }
}
