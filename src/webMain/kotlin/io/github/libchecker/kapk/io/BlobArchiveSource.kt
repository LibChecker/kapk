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

private fun parts(): JsAny = js("[]")
private fun append(list: JsAny, part: Blob): Unit = js("list.push(part)")
private fun combined(list: JsAny): Blob = js("new Blob(list)")

// Start with a small compressed range for header probes. Continue on demand if
// the first range does not produce the requested prefix.
private fun prefixStream(blob: Blob): JsAny = js("""(() => {
    let at = 0;
    let cancelled = false;
    return new ReadableStream({
        pull(controller) {
            if (at === blob.size) { controller.close(); return; }
            const end = Math.min(at + (at === 0 ? 2048 : 32768), blob.size);
            const part = blob.slice(at, end);
            at = end;
            return part.arrayBuffer().then(data => {
                if (!cancelled) controller.enqueue(new Uint8Array(data));
            });
        },
        cancel() { cancelled = true; }
    }, { highWaterMark: 0 });
})()""")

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

/** Takes ownership of a fresh, complete ArrayBuffer. */
internal expect fun Int8Array.asBlock(): ByteArray

internal class BlobArchiveSource(private val blob: Blob) : RangeSource {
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

    override suspend fun readRanges(ranges: List<ReadRange>): ByteArray {
        check(!closed)
        val list = parts()
        for (r in ranges) append(list, range(r.offset, r.count.toLong()))
        val data = bytes(combined(list)).await()
        return data.asBlock()
    }

    override suspend fun readAt(offset: Long, count: Int): ByteArray {
        val data = bytes(range(offset, count.toLong())).await()
        check(data.length == count)
        return data.asBlock()
    }

    override suspend fun inflateTo(offset: Long, count: Long, emit: suspend (ByteArray) -> Unit) {
        inflateStream(stream(range(offset, count)), emit)
    }

    override suspend fun inflateInto(offset: Long, count: Long, target: InflateTarget) {
        decode(stream(range(offset, count))) { chunk, start, length ->
            // Never write past the declared size, even when the pooled array is larger.
            if (length <= target.remaining) chunk.copyBlock(start, target.bytes, target.written, length)
            target.accept(length)
        }
    }

    override suspend fun inflatePrefix(offset: Long, count: Long, emit: suspend (ByteArray) -> Unit) {
        inflateStream(prefixStream(range(offset, count)), emit)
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
    decode(input) { chunk, start, length ->
        emit(ByteArray(length) { chunk[start + it] })
    }
}

internal expect fun Int8Array.copyBlock(start: Int, target: ByteArray, offset: Int, count: Int)

private suspend inline fun decode(input: JsAny, deliver: (Int8Array, Int, Int) -> Unit) {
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
                deliver(chunk, start, length)
                start += length
            }
        }
    } finally {
        cancel(reader)
    }
}
