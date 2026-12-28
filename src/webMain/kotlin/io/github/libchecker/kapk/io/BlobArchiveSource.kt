@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.libchecker.kapk.io

import kotlin.js.JsAny
import kotlin.js.Promise
import kotlinx.coroutines.await
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.khronos.webgl.Int8Array
import org.khronos.webgl.get
import org.khronos.webgl.set
import org.w3c.files.Blob

// The generated Blob.slice binding uses Int offsets. Keep ranges above 2 GiB intact.
private fun slice(blob: Blob, start: Double, end: Double): Blob = js("blob.slice(start, end)")
private fun sizeOf(blob: Blob): Double = js("blob.size")
private fun bytes(blob: Blob): Promise<Int8Array> =
    js("blob.arrayBuffer().then(buffer => new Int8Array(buffer))")

private fun stream(blob: Blob): JsAny = js("blob.stream()")

private fun arrayStream(count: Int, read: (Int, Int) -> Int8Array): JsAny = js("""(() => {
    let at = 0;
    return new ReadableStream({
        pull(controller) {
            if (at === count) { controller.close(); return; }
            const n = Math.min(count - at, 8192);
            controller.enqueue(read(at, n));
            at += n;
        }
    });
})()""")

private fun inflater(input: JsAny): JsAny? = js("""(() => {
    let decoder;
    try { decoder = new DecompressionStream('deflate-raw'); }
    catch (error) { return null; }
    return input.pipeThrough(decoder).getReader();
})()""")

private fun next(reader: JsAny): Promise<Int8Array?> =
    js("reader.read().then(r => r.done ? null : new Int8Array(r.value.buffer, r.value.byteOffset, r.value.byteLength))")

private fun cancel(reader: JsAny): Unit = js("reader.cancel().catch(() => {})")

internal class BlobArchiveSource(private val blob: Blob) : ArchiveSource {
    private var closed = false
    override val size = sizeOf(blob).also {
        require(it in 0.0..9007199254740991.0 && it % 1.0 == 0.0)
    }.toLong()

    private suspend fun range(offset: Long, count: Long): Blob {
        check(!closed)
        checkRange(size, offset, count)
        currentCoroutineContext().ensureActive()
        return slice(blob, offset.toDouble(), (offset + count).toDouble())
    }

    override suspend fun readAt(offset: Long, count: Int): ByteArray {
        val data = bytes(range(offset, count.toLong())).await()
        check(data.length == count)
        return ByteArray(count) { data[it] }
    }

    override suspend fun inflateTo(offset: Long, count: Long, emit: suspend (ByteArray) -> Unit) {
        inflateStream(stream(range(offset, count)), emit)
    }

    override fun close() {
        closed = true
    }
}

internal actual suspend fun inflateBytes(
    bytes: ByteArray,
    offset: Int,
    count: Int,
    emit: suspend (ByteArray) -> Unit,
) {
    val input = arrayStream(count) { start, n ->
        val data = Int8Array(n)
        for (i in 0 until n) data[i] = bytes[offset + start + i]
        data
    }
    inflateStream(input, emit)
}

private suspend fun inflateStream(input: JsAny, emit: suspend (ByteArray) -> Unit) {
    val reader = inflater(input)
        ?: throw UnsupportedOperationException("DecompressionStream lacks deflate-raw support")
    try {
        while (true) {
            currentCoroutineContext().ensureActive()
            val chunk = next(reader).await() ?: break
            var start = 0
            while (start < chunk.length) {
                currentCoroutineContext().ensureActive()
                val length = minOf(8192, chunk.length - start)
                emit(ByteArray(length) { chunk[start + it] })
                start += length
            }
        }
    } finally {
        cancel(reader)
    }
}
