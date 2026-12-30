package io.github.libchecker.kapk

import io.github.libchecker.kapk.binary.XmlStringPool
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

/** Return null from [child] to skip an entire subtree's attributes. */
interface XmlElementVisitor {
    fun child(name: XmlName): XmlElementVisitor? = null
    fun attribute(attribute: XmlAttribute) {}
    fun end() {}
}

/** Reads compiled Android XML. The root element has depth zero. */
object BinaryXml {
    suspend fun format(bytes: ByteArray, limits: XmlFormatLimits = XmlFormatLimits()): ParseResult<String> =
        render(bytes, limits, false).map { it.text }

    suspend fun formatWithTokens(bytes: ByteArray, limits: XmlFormatLimits = XmlFormatLimits()): ParseResult<FormattedXml> =
        render(bytes, limits, true)

    private suspend fun render(bytes: ByteArray, limits: XmlFormatLimits, tokens: Boolean): ParseResult<FormattedXml> {
        val context = currentCoroutineContext()
        val formatter = XmlFormatter(tokens, limits) { context.ensureActive() }
        return visitChecked(bytes, onEvent = formatter::accept).flatMap { formatter.finish() }
    }

    @Throws(Exception::class)
    suspend fun visit(
        bytes: ByteArray,
        include: (depth: Int, element: XmlName, attribute: XmlName) -> Boolean = { _, _, _ -> true },
        onEvent: (XmlEvent) -> Unit,
    ) = decode(bytes, { _, _ -> true }, include, null, onEvent)

    /**
     * Check an optional root and report damaged non-root attribute strings without losing later events.
     * Structural errors fail the visit. Callbacks may already have run when a failure is returned.
     */
    @Throws(Exception::class)
    suspend fun visitChecked(
        bytes: ByteArray,
        root: XmlName? = null,
        include: (depth: Int, element: XmlName, attribute: XmlName) -> Boolean = { _, _, _ -> true },
        onEvent: (XmlEvent) -> Unit,
    ): ParseResult<Unit> = parse { issues ->
        decode(
            bytes,
            { depth, name ->
                require(depth != 0 || root == null || name == root) { "Unexpected XML root" }
                true
            },
            { depth, element, attribute -> userCallback { include(depth, element, attribute) } },
            { name, line ->
                if (issues.size >= 1024) throw BudgetExceeded(Limit.NODES)
                issues += ParseIssue(IssueKind.MALFORMED, "Invalid ${name.local} at line $line")
            },
        ) { event -> userCallback { onEvent(event) } }
    }

    /**
     * Synchronous projection over an already inflated XML file. Only selected elements deliver
     * attributes. Namespace and text records are not projected. Their framing is still checked.
     * [validateStringPool] also checks lengths, terminators and style bounds for unselected strings.
     */
    @Throws(Exception::class)
    fun visitElements(
        bytes: ByteArray,
        checkCancelled: () -> Unit = {},
        validateStringPool: Boolean = false,
        root: (XmlName) -> XmlElementVisitor?,
    ): ParseResult<Unit> = parse { issues ->
        val visitors = mutableListOf<XmlElementVisitor?>()
        decodeBytes(
            bytes,
            { depth, name ->
                val visitor = userCallback {
                    if (depth == 0) root(name) else visitors.last()?.child(name)
                }
                visitors.add(visitor)
                visitor != null
            },
            { _, _, _ -> true },
            { name, line ->
                if (issues.size >= 1024) throw BudgetExceeded(Limit.NODES)
                issues += ParseIssue(IssueKind.MALFORMED, "Invalid ${name.local} at line $line")
            },
            { userCallback { checkCancelled() } },
            visitors,
            null,
            validateStringPool,
        )
    }

    internal suspend fun decode(
        bytes: ByteArray,
        readAttributes: (Int, XmlName) -> Boolean,
        include: (Int, XmlName, XmlName) -> Boolean,
        invalidValue: ((XmlName, Long) -> Unit)?,
        onEvent: (XmlEvent) -> Unit,
    ) {
        val context = currentCoroutineContext()
        decodeBytes(bytes, readAttributes, include, invalidValue, { context.ensureActive() }, null, onEvent)
    }

    private fun decodeBytes(
        bytes: ByteArray,
        readAttributes: (Int, XmlName) -> Boolean,
        include: (Int, XmlName, XmlName) -> Boolean,
        invalidValue: ((XmlName, Long) -> Unit)?,
        checkCancelled: () -> Unit,
        visitors: MutableList<XmlElementVisitor?>?,
        onEvent: ((XmlEvent) -> Unit)?,
        validateStringPool: Boolean = false,
    ) {
        if (bytes.size > 16 * 1024 * 1024) throw BudgetExceeded(Limit.WINDOW)
        val input = BinaryReader(bytes)
        require(input.readU16Le() == 3)
        val rootSize = input.readU16Le()
        require(rootSize >= 8 && input.readU32Le() == bytes.size.toLong()) { "Invalid binary XML header" }
        input.seek(rootSize)
        val stack = mutableListOf<XmlName>()
        val namespaces = mutableListOf<XmlEvent.Namespace>()
        var pool: XmlStringPool? = null
        var resourceMap: BinaryReader? = null
        var seenRoot = false
        var nodes = 0
        while (input.remaining > 0) {
            checkCancelled()
            val start = input.position
            val type = input.readU16Le()
            val header = input.readU16Le()
            val size = input.readU32Le().checkedInt()
            require(header >= 8 && size in header..(input.size - start)) { "Invalid chunk bounds at $start" }
            input.seek(start + size)
            if (++nodes > 262144) throw BudgetExceeded(Limit.NODES)
            when (type) {
                1 -> {
                    require(pool == null && !seenRoot)
                    pool = XmlStringPool(input.windowAt(start, size), header, checkCancelled)
                    if (validateStringPool) pool.checkBounds()
                }
                0x180 -> {
                    require(!seenRoot && resourceMap == null)
                    val length = size - header
                    require(length % 4 == 0 && length / 4 <= requireNotNull(pool).count)
                    resourceMap = input.windowAt(start + header, length)
                }
                in 0x100..0x104 -> {
                    val strings = requireNotNull(pool)
                    require(header >= 16)
                    val line = input.u32At(start + 8)
                    val body = input.windowAt(start + header, size - header)
                    val depth = stack.size
                    when (type) {
                        0x100, 0x101 -> {
                            val prefix = strings.optional(body.readU32Le())
                            val uri = strings.get(body.readU32Le())
                            val event = XmlEvent.Namespace(prefix, uri, type == 0x100, depth, line)
                            if (event.opening) {
                                if (namespaces.size >= 1024) throw BudgetExceeded(Limit.DEPTH)
                                namespaces.add(event)
                            } else {
                                val start = requireNotNull(namespaces.removeLastOrNull())
                                require(start.depth == depth && start.prefix == prefix && start.uri == uri)
                            }
                            onEvent?.invoke(event)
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
                            val visitor = visitors?.last()
                            val attrs = when {
                                selected == 0 -> emptyList()
                                visitor != null -> {
                                    body.attributes(selected, stride, strings, resourceMap, depth, name, line, checkCancelled, include, invalidValue) {
                                        userCallback { visitor.attribute(it) }
                                    }
                                    emptyList()
                                }
                                else -> buildList(selected) {
                                    body.attributes(selected, stride, strings, resourceMap, depth, name, line, checkCancelled, include, invalidValue) {
                                        add(it)
                                    }
                                }
                            }
                            stack.add(name)
                            onEvent?.invoke(XmlEvent.Start(name, attrs, depth, line))
                        }
                        0x103 -> {
                            val name = body.name(strings)
                            require(stack.removeLastOrNull() == name) { "Unbalanced element" }
                            visitors?.removeAt(visitors.lastIndex)?.let { userCallback { it.end() } }
                            onEvent?.invoke(XmlEvent.End(name, stack.size, line))
                        }
                        0x104 -> {
                            require(depth > 0 && body.size >= 12)
                            if (onEvent != null) {
                                val text = strings.get(body.readU32Le())
                                onEvent(XmlEvent.Text(text, body.valueBits().xmlText(strings), depth, line))
                            }
                        }
                    }
                }
                else -> throw UnsupportedOperationException("Unknown XML chunk $type")
            }
        }
        checkCancelled()
        require(seenRoot && stack.isEmpty() && namespaces.isEmpty()) { "Incomplete binary XML" }
    }

    private fun BinaryReader.attributes(
        selected: Int,
        stride: Int,
        strings: XmlStringPool,
        resourceMap: BinaryReader?,
        depth: Int,
        name: XmlName,
        line: Long,
        checkCancelled: () -> Unit,
        include: (Int, XmlName, XmlName) -> Boolean,
        invalidValue: ((XmlName, Long) -> Unit)?,
        emit: (XmlAttribute) -> Unit,
    ) {
        repeat(selected) { i ->
            if (i % 128 == 0) checkCancelled()
            // The element already bounded the complete attribute array. Keep each value
            // inside its own stride even when no new reader is allocated for it.
            val next = position + stride
            val ns = strings.optional(readU32Le())
            val key = readU32Le()
            val attr = strings.name(ns, key)
            if (include(depth, name, attr)) {
                val report = if (depth == 0) null else invalidValue
                val rawIndex = readU32Le()
                val raw = try {
                    strings.optional(rawIndex)
                } catch (e: Exception) {
                    if (report == null || !e.isXmlValueError()) throw e
                    report(attr, line)
                    null
                }
                val bits = valueBits(xmlAttribute = true, available = stride - 12)
                val value = try {
                    bits.xmlText(strings)
                } catch (e: Exception) {
                    if (report == null || !e.isXmlValueError()) throw e
                    report(attr, line)
                    // Keep the key and raw index even when the referenced string is missing.
                    bits
                }
                val id = if (resourceMap != null && key < resourceMap.size / 4) {
                    resourceMap.u32At(key.toInt() * 4).toInt()
                } else null
                emit(XmlAttribute(attr, id, raw, value))
            }
            if (position != next) seek(next)
        }
    }

    private fun AndroidValue.xmlText(pool: XmlStringPool) =
        if (type == 3) copy(text = pool.get(data.toLong() and 0xffffffffL)) else this

    private fun BinaryReader.name(pool: XmlStringPool) =
        pool.name(pool.optional(readU32Le()), readU32Le())
}

private fun Exception.isXmlValueError() = this is IllegalArgumentException || this is CharacterCodingException
