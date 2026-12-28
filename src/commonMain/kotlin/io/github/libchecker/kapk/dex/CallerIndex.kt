package io.github.libchecker.kapk.dex

import io.github.libchecker.kapk.DexCallerIndexStats
import io.github.libchecker.kapk.DexHeader
import io.github.libchecker.kapk.DexReferenceKind
import io.github.libchecker.kapk.DexTraversal
import io.github.libchecker.kapk.io.BudgetExceeded
import io.github.libchecker.kapk.io.Limit
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

private const val PAGE = 1024
private const val STRIDE = 5

/** Posting IDs are one-based in traversal order. Zero ends a list. */
internal class CallerIndex(private val header: DexHeader, private val maxBytes: Long) {
    private val heads: IntArray
    private val pages = mutableListOf<IntArray>()
    private var count = 0
    var bytes = 0L
        private set
    lateinit var stats: DexCallerIndexStats
        private set

    init {
        require(maxBytes >= 0)
        val keys = header.strings.toLong() + header.methods
        if (keys > Int.MAX_VALUE || keys * 4 > maxBytes) throw BudgetExceeded(Limit.INDEX)
        heads = IntArray(keys.toInt())
        bytes = keys * 4
    }

    fun add(owner: Int, method: Int, pc: Int, kind: DexReferenceKind, id: Int) {
        val slot = count % PAGE
        if (slot == 0) {
            val capacity = minOf(PAGE.toLong(), (maxBytes - bytes) / (4 * STRIDE)).toInt()
            if (capacity == 0) throw BudgetExceeded(Limit.INDEX)
            pages += IntArray(capacity * STRIDE)
            bytes += capacity * STRIDE * 4
        }
        val page = pages.last()
        val at = slot * STRIDE
        if (at >= page.size) throw BudgetExceeded(Limit.INDEX)
        page[at] = if (kind == DexReferenceKind.STRING) id else header.strings + id
        page[at + 1] = owner
        page[at + 2] = method
        page[at + 3] = pc
        count++
    }

    suspend fun finish(traversal: DexTraversal) {
        val context = currentCoroutineContext()
        for (i in count - 1 downTo 0) {
            if (i % PAGE == 0) context.ensureActive()
            val page = pages[i / PAGE]
            val at = (i % PAGE) * STRIDE
            val key = page[at]
            page[at + 4] = heads[key]
            heads[key] = i + 1
        }
        stats = DexCallerIndexStats(bytes, count, traversal)
    }

    /** Merge the requested posting lists by occurrence without allocating an object per hit. */
    suspend fun visit(
        strings: IntArray,
        methods: IntArray,
        emit: suspend (owner: Int, caller: Int, position: Int, kind: DexReferenceKind, id: Int) -> Boolean,
    ) {
        val heap = IntArray(strings.size + methods.size)
        var length = 0
        for (id in strings) if (heads[id] != 0) heap[length++] = heads[id]
        for (id in methods) {
            val head = heads[header.strings + id]
            if (head != 0) heap[length++] = head
        }
        heap.sort(0, length)
        val context = currentCoroutineContext()
        while (length > 0) {
            context.ensureActive()
            val row = heap[0] - 1
            val page = pages[row / PAGE]
            val at = row % PAGE * STRIDE
            val key = page[at]
            val string = key < header.strings
            val kind = if (string) DexReferenceKind.STRING else DexReferenceKind.METHOD
            val id = if (string) key else key - header.strings
            if (!emit(page[at + 1], page[at + 2], page[at + 3], kind, id)) return
            val next = page[at + 4]
            val value = if (next == 0) heap[--length] else next
            var root = 0
            while (root * 2 + 1 < length) {
                var child = root * 2 + 1
                if (child + 1 < length && heap[child + 1] < heap[child]) child++
                if (heap[child] >= value) break
                heap[root] = heap[child]
                root = child
            }
            heap[root] = value
        }
    }
}
