package io.github.libchecker.kapk

import io.github.libchecker.kapk.binary.Chunk
import io.github.libchecker.kapk.binary.StringPool
import io.github.libchecker.kapk.binary.binaryInput
import io.github.libchecker.kapk.binary.checkedInt
import io.github.libchecker.kapk.io.BinaryReader
import io.github.libchecker.kapk.io.BudgetExceeded
import io.github.libchecker.kapk.io.Limit
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

const val ANDROID_NAMESPACE = "http://schemas.android.com/apk/res/android"

data class XmlName(val namespace: String?, val local: String)

data class XmlAttribute(
    val name: XmlName,
    val resourceId: Int?,
    val raw: String?,
    val value: AndroidValue,
) {
    /** Compiled strings take precedence over their source spelling, including an invalid string. */
    val stringValue: String? get() = if (value.type == 3) value.text else raw

    fun matchesAndroid(local: String, frameworkId: Int = 0): Boolean {
        val id = resourceId ?: 0
        if (frameworkId != 0 && id != 0 && id != -1) return id == frameworkId
        return name.local == local && (name.namespace == ANDROID_NAMESPACE ||
            (name.namespace == null && id ushr 24 == 1))
    }
}

/** Attribute IDs survive AAPT2's --no-xml-namespaces option. Reject ambiguous values. */
fun List<XmlAttribute>.android(local: String, frameworkId: Int = 0): XmlAttribute? {
    var result: XmlAttribute? = null
    for (attribute in this) {
        if (attribute.matchesAndroid(local, frameworkId)) {
            require(result == null) { "Duplicate Android attribute $local" }
            result = attribute
        }
    }
    return result
}

sealed interface XmlEvent {
    val line: Long
    val depth: Int

    data class Namespace(
        val prefix: String?,
        val uri: String,
        val opening: Boolean,
        override val depth: Int,
        override val line: Long,
    ) : XmlEvent

    data class Start(
        val name: XmlName,
        val attributes: List<XmlAttribute>,
        override val depth: Int,
        override val line: Long,
    ) : XmlEvent

    data class End(val name: XmlName, override val depth: Int, override val line: Long) : XmlEvent
    data class Text(
        val text: String,
        val value: AndroidValue,
        override val depth: Int,
        override val line: Long,
    ) : XmlEvent
}

/** Reads compiled Android XML. The root element has depth zero. */
object BinaryXml {
    @Throws(Exception::class)
    suspend fun visit(
        bytes: ByteArray,
        include: (depth: Int, element: XmlName, attribute: XmlName) -> Boolean = { _, _, _ -> true },
        onEvent: (XmlEvent) -> Unit,
    ) = decode(bytes, { _, _ -> true }, include, null, onEvent)

    internal suspend fun decode(
        bytes: ByteArray,
        readAttributes: (Int, XmlName) -> Boolean,
        include: (Int, XmlName, XmlName) -> Boolean,
        invalidValue: ((XmlName, Long) -> Unit)?,
        onEvent: (XmlEvent) -> Unit,
    ) {
        if (bytes.size > 16 * 1024 * 1024) throw BudgetExceeded(Limit.WINDOW)
        val input = bytes.binaryInput()
        val root = Chunk.read(input, 0, bytes.size.toLong())
        require(root.type == 3 && root.size == bytes.size.toLong()) { "Invalid binary XML header" }
        val stack = mutableListOf<XmlName>()
        val namespaces = mutableListOf<XmlEvent.Namespace>()
        val context = currentCoroutineContext()
        var pool: StringPool? = null
        var resourceMap: BinaryReader? = null
        var seenRoot = false
        var cursor = root.body
        var nodes = 0
        while (cursor < root.end) {
            context.ensureActive()
            val chunk = Chunk.read(input, cursor, root.end)
            cursor = chunk.end
            if (++nodes > 262144) throw BudgetExceeded(Limit.NODES)
            when (chunk.type) {
                1 -> {
                    require(pool == null && !seenRoot)
                    pool = StringPool.read(chunk)
                }
                0x180 -> {
                    require(!seenRoot && resourceMap == null)
                    val length = (chunk.end - chunk.body).checkedInt()
                    require(length % 4 == 0 && length / 4 <= requireNotNull(pool).count)
                    resourceMap = input.read(chunk.body, length)
                }
                in 0x100..0x104 -> {
                    val strings = requireNotNull(pool)
                    require(chunk.headerSize >= 16)
                    val line = chunk.read(8, 4).readU32Le()
                    val body = input.read(chunk.body, (chunk.end - chunk.body).checkedInt())
                    val depth = stack.size
                    when (chunk.type) {
                        0x100, 0x101 -> {
                            val prefix = strings.optional(body.readU32Le())
                            val uri = strings.get(body.readU32Le())
                            val event = XmlEvent.Namespace(prefix, uri, chunk.type == 0x100, depth, line)
                            if (event.opening) {
                                if (namespaces.size >= 1024) throw BudgetExceeded(Limit.DEPTH)
                                namespaces.add(event)
                            } else {
                                val start = requireNotNull(namespaces.removeLastOrNull())
                                require(start.depth == depth && start.prefix == prefix && start.uri == uri)
                            }
                            onEvent(event)
                        }
                        0x102 -> {
                            if (depth >= 256) throw BudgetExceeded(Limit.DEPTH)
                            require(depth > 0 || !seenRoot) { "Multiple XML roots" }
                            seenRoot = true
                            val name = body.name(strings)
                            val start = body.readU16Le()
                            val stride = body.readU16Le()
                            val count = body.readU16Le()
                            require(start in 20..body.size && stride >= 20 && count <= (body.size - start) / stride)
                            body.seek(start)
                            // Structural checks above still apply to unrequested elements.
                            val selected = if (readAttributes(depth, name)) count else 0
                            val attrs = if (selected == 0) emptyList() else buildList<XmlAttribute>(selected) {
                                repeat(selected) { i ->
                                    if (i % 128 == 0) context.ensureActive()
                                    val field = body.readWindow(stride)
                                    val ns = strings.optional(field.readU32Le())
                                    val key = field.readU32Le()
                                    val attr = XmlName(ns, strings.get(key))
                                    if (include(depth, name, attr)) {
                                        val report = if (depth == 0) null else invalidValue
                                        val rawIndex = field.readU32Le()
                                        val raw = try {
                                            strings.optional(rawIndex)
                                        } catch (e: Exception) {
                                            if (report == null || !e.isXmlValueError()) throw e
                                            report(attr, line)
                                            null
                                        }
                                        val bits = field.valueBits(xmlAttribute = true)
                                        val value = try {
                                            bits.withText(strings)
                                        } catch (e: Exception) {
                                            if (report == null || !e.isXmlValueError()) throw e
                                            report(attr, line)
                                            // Keep the key and raw index even when the referenced string is missing.
                                            bits
                                        }
                                        val id = resourceMap?.takeIf { key < it.size / 4 }?.run {
                                            seek(key.toInt() * 4)
                                            readU32Le().toInt()
                                        }
                                        add(XmlAttribute(attr, id, raw, value))
                                    }
                                }
                            }
                            stack.add(name)
                            onEvent(XmlEvent.Start(name, attrs, depth, line))
                        }
                        0x103 -> {
                            val name = body.name(strings)
                            require(stack.removeLastOrNull() == name) { "Unbalanced element" }
                            onEvent(XmlEvent.End(name, stack.size, line))
                        }
                        0x104 -> {
                            require(depth > 0)
                            val text = strings.get(body.readU32Le())
                            onEvent(XmlEvent.Text(text, body.typedValue(strings), depth, line))
                        }
                    }
                }
                else -> throw UnsupportedOperationException("Unknown XML chunk ${chunk.type}")
            }
        }
        context.ensureActive()
        require(seenRoot && stack.isEmpty() && namespaces.isEmpty()) { "Incomplete binary XML" }
    }

    private suspend fun BinaryReader.name(pool: StringPool) =
        XmlName(pool.optional(readU32Le()), pool.get(readU32Le()))
}

private fun Exception.isXmlValueError() = this is IllegalArgumentException || this is CharacterCodingException
