package io.github.libchecker.kapk

import io.github.libchecker.kapk.io.BudgetExceeded
import io.github.libchecker.kapk.io.Limit

enum class XmlTokenKind { TAG, PREFIX, ATTRIBUTE_NAME, ATTRIBUTE_VALUE, TEXT, COMMENT }
data class XmlToken(val kind: XmlTokenKind, val start: Int, val endExclusive: Int)
data class FormattedXml(val text: String, val tokens: List<XmlToken>)
data class XmlFormatLimits(val maxChars: Int = 8 * 1024 * 1024, val maxTokens: Int = 262144) {
    init { require(maxChars >= 0 && maxTokens >= 0) }
}

private const val XML_URI = "http://www.w3.org/XML/1998/namespace"
private const val XMLNS_URI = "http://www.w3.org/2000/xmlns/"

/** Feed one document. Formatting waits for the last child so late text can suppress indentation. */
class XmlFormatter(
    private val withTokens: Boolean = false,
    private val limits: XmlFormatLimits = XmlFormatLimits(),
    private val checkCancelled: () -> Unit = {},
) {
    private sealed interface Node
    private class Content(val value: String, val comment: Boolean) : Node
    private class Element(
        val name: XmlName,
        val attrs: List<Pair<XmlName, String>>,
        val empty: Boolean?,
        val declarations: Map<String, String>,
    ) : Node {
        val children = mutableListOf<Node>()
        var mixed = false
    }

    private val document = mutableListOf<Node>()
    private val stack = mutableListOf<Element>()
    private val pending = linkedMapOf<String, String>()
    private val closing = mutableListOf<Pair<String, String>>()
    private val issues = mutableListOf<ParseIssue>()
    private var root = false
    private var failure: ParseIssue? = null
    private var nodes = 0
    private var chars = 0
    private var finished = false

    private inline fun feed(block: () -> Unit) {
        check(!finished)
        if (failure != null) return
        checkCancelled()
        try {
            if (++nodes > 262144) throw BudgetExceeded(Limit.NODES)
            block()
        } catch (e: Exception) {
            failure = e.asIssue()
        }
    }

    private fun charge(s: String) {
        if (s.length > limits.maxChars - chars) throw BudgetExceeded(Limit.OUTPUT)
        chars += s.length
    }

    fun accept(event: XmlEvent) {
        when (event) {
            is XmlEvent.Namespace -> namespace(event.prefix, event.uri, event.opening)
            is XmlEvent.End -> end(event.name)
            is XmlEvent.Text -> text(event.text)
            is XmlEvent.Start -> feed {
                begin(event.name, event.attributes.map { a ->
                    a.name to (a.stringValue ?: a.value.display {
                        if (issues.size >= 1024) throw BudgetExceeded(Limit.NODES)
                        issues += ParseIssue(IssueKind.UNSUPPORTED, "Unknown value for ${a.name.local}")
                    })
                }, null)
            }
        }
    }

    fun namespace(prefix: String?, uri: String, opening: Boolean) = feed {
        val key = prefix.orEmpty()
        if (opening) {
            require(closing.isEmpty() && key !in pending)
            if (pending.size >= 1024) throw BudgetExceeded(Limit.DEPTH)
            require(key != "xmlns" && uri != XMLNS_URI && (key == "xml") == (uri == XML_URI))
            if (key.isNotEmpty()) {
                validateName(key)
                require(uri.isNotEmpty())
            }
            charge(key)
            charge(uri)
            pending[key] = uri
        } else {
            require(closing.removeLastOrNull() == (key to uri))
        }
    }

    /** Even an explicitly empty element needs a matching [end]. */
    fun start(name: XmlName, attributes: List<Pair<XmlName, String>> = emptyList(), empty: Boolean? = null) =
        feed { begin(name, attributes, empty) }

    private fun begin(name: XmlName, attrs: List<Pair<XmlName, String>>, empty: Boolean?) {
        require(closing.isEmpty())
        if (stack.size >= 256) throw BudgetExceeded(Limit.DEPTH)
        if (attrs.size > 65535) throw BudgetExceeded(Limit.NODES)
        if (stack.isEmpty()) {
            require(!root) { "Multiple XML roots" }
            root = true
        }
        charge(name.local)
        val keys = mutableSetOf<XmlName>()
        for ((key, value) in attrs) {
            if (keys.size % 128 == 0) checkCancelled()
            charge(key.local)
            charge(value)
            require(keys.add(key) && key != XmlName(null, "xmlns")) { "Duplicate or reserved attribute" }
        }
        val element = Element(name, attrs.toList(), empty, pending.toMap())
        pending.clear()
        (stack.lastOrNull()?.children ?: document).add(element)
        stack.add(element)
    }

    fun text(value: String) = feed {
        require(pending.isEmpty() && closing.isEmpty())
        val parent = requireNotNull(stack.lastOrNull())
        charge(value)
        parent.mixed = true
        parent.children.add(Content(value, false))
    }

    fun comment(value: String) = feed {
        require(pending.isEmpty() && closing.isEmpty())
        charge(value)
        require("--" !in value && !value.endsWith('-'))
        (stack.lastOrNull()?.children ?: document).add(Content(value, true))
    }

    fun end(name: XmlName) = feed {
        require(pending.isEmpty() && closing.isEmpty())
        val element = requireNotNull(stack.removeLastOrNull())
        require(element.name == name && (element.empty != true || element.children.isEmpty()))
        closing.addAll(element.declarations.toList())
    }

    fun finish(): ParseResult<FormattedXml> {
        check(!finished)
        finished = true
        checkCancelled()
        failure?.let { return ParseResult.Failure(it, issues) }
        return parse {
            require(root && stack.isEmpty() && pending.isEmpty() && closing.isEmpty()) { "Incomplete XML" }
            it.addAll(issues)
            document.forEachIndexed { i, node ->
                if (i > 0) append("\n")
                render(node, 0, mapOf("xml" to XML_URI))
            }
            FormattedXml(output.toString(), tokens.orEmpty())
        }
    }

    private val output = StringBuilder()
    private val tokens = if (withTokens) mutableListOf<XmlToken>() else null
    private var serial = 0

    private fun append(s: String) {
        if (s.length > limits.maxChars - output.length) throw BudgetExceeded(Limit.OUTPUT)
        output.append(s)
    }

    private inline fun mark(kind: XmlTokenKind, write: () -> Unit) {
        val start = output.length
        write()
        if (tokens != null && output.length > start) {
            if (tokens.size >= limits.maxTokens) throw BudgetExceeded(Limit.NODES)
            tokens.add(XmlToken(kind, start, output.length))
        }
    }

    private fun qualified(prefix: String, local: String, kind: XmlTokenKind) {
        if (prefix.isNotEmpty()) {
            mark(XmlTokenKind.PREFIX) { append(prefix) }
            append(":")
        }
        mark(kind) { append(local) }
    }

    private fun escaped(s: String, attribute: Boolean, comment: Boolean = false) {
        var from = 0
        for (i in s.indices) {
            if (i % 4096 == 0) checkCancelled()
            val c = s[i]
            require(c >= ' ' || c == '\n' || c == '\t' || c == '\r')
            require(c.code < 0xfffe)
            if (c.isHighSurrogate()) require(s.getOrNull(i + 1)?.isLowSurrogate() == true)
            if (c.isLowSurrogate()) require(s.getOrNull(i - 1)?.isHighSurrogate() == true)
            if (comment) continue
            val replacement = when (c) {
                '&' -> "&amp;"
                '<' -> "&lt;"
                '>' -> "&gt;"
                '"' -> if (attribute) "&quot;" else continue
                '\r' -> "&#13;"
                '\n' -> if (attribute) "&#10;" else continue
                '\t' -> if (attribute) "&#9;" else continue
                else -> continue
            }
            append(s.substring(from, i))
            append(replacement)
            from = i + 1
        }
        append(s.substring(from))
    }

    private fun newline(depth: Int) = append("\n" + "    ".repeat(depth))

    private fun render(node: Node, depth: Int, inherited: Map<String, String>) {
        checkCancelled()
        when (node) {
            is Content -> if (node.comment) mark(XmlTokenKind.COMMENT) {
                append("<!--")
                escaped(node.value, false, true)
                append("-->")
            } else mark(XmlTokenKind.TEXT) { escaped(node.value, false) }
            is Element -> renderElement(node, depth, inherited)
        }
    }

    private fun renderElement(e: Element, depth: Int, inherited: Map<String, String>) {
        val declarations = e.declarations.toMutableMap()
        val scope = inherited.toMutableMap()
        scope.putAll(declarations)
        if (scope.size > 1025) throw BudgetExceeded(Limit.DEPTH)
        fun prefix(name: XmlName, attr: Boolean): String {
            checkCancelled()
            validateName(name.local)
            val uri = name.namespace
            if (uri == null) {
                if (!attr && !scope[""].isNullOrEmpty()) {
                    require("" !in declarations)
                    declarations[""] = ""
                    scope[""] = ""
                }
                return ""
            }
            require(uri.isNotEmpty() && uri != XMLNS_URI)
            scope.entries.firstOrNull { it.value == uri && (!attr || it.key.isNotEmpty()) }?.let { return it.key }
            if (scope.size >= 1025) throw BudgetExceeded(Limit.DEPTH)
            var key: String
            do { key = "ns${++serial}" } while (key in scope)
            declarations[key] = uri
            scope[key] = uri
            return key
        }
        val tag = prefix(e.name, false)
        val prefixes = e.attrs.map { prefix(it.first, true) }
        append("<")
        qualified(tag, e.name.local, XmlTokenKind.TAG)
        fun attribute(p: String, local: String, value: String) {
            if (declarations.size + e.attrs.size > 1) newline(depth + 1) else append(" ")
            qualified(p, local, XmlTokenKind.ATTRIBUTE_NAME)
            append("=\"")
            mark(XmlTokenKind.ATTRIBUTE_VALUE) { escaped(value, true) }
            append("\"")
        }
        for ((key, uri) in declarations) {
            if (key.isEmpty()) attribute("", "xmlns", uri) else attribute("xmlns", key, uri)
        }
        e.attrs.forEachIndexed { i, (name, value) -> attribute(prefixes[i], name.local, value) }
        if (e.children.isEmpty() && e.empty != false) {
            append(" />")
            return
        }
        append(">")
        for (child in e.children) {
            if (!e.mixed) newline(depth + 1)
            render(child, depth + 1, scope)
        }
        if (!e.mixed && e.children.isNotEmpty()) newline(depth)
        append("</")
        qualified(tag, e.name.local, XmlTokenKind.TAG)
        append(">")
    }
}

private fun validateName(s: String) {
    require(s.isNotEmpty())
    var i = 0
    while (i < s.length) {
        val first = i == 0
        var c = s[i++].code
        if (c in 0xd800..0xdbff) {
            require(i < s.length && s[i].isLowSurrogate())
            c = 0x10000 + ((c - 0xd800) shl 10) + (s[i++].code - 0xdc00)
        }
        // XML 1.0 (Fifth Edition), NCName without a colon.
        require(c == 95 || c in 65..90 || c in 97..122 || c in 0xc0..0xd6 ||
            c in 0xd8..0xf6 || c in 0xf8..0x2ff || c in 0x370..0x37d || c in 0x37f..0x1fff ||
            c in 0x200c..0x200d || c in 0x2070..0x218f || c in 0x2c00..0x2fef ||
            c in 0x3001..0xd7ff || c in 0xf900..0xfdcf || c in 0xfdf0..0xfffd ||
            c in 0x10000..0xeffff || !first && (c == 45 || c == 46 || c in 48..57 ||
            c == 0xb7 || c in 0x300..0x36f || c in 0x203f..0x2040)) { "Invalid XML name" }
    }
}

private fun AndroidValue.display(unknown: () -> Unit): String {
    val hex = data.toUInt().toString(16).padStart(8, '0')
    return when (type) {
        0 -> if (data == 1) "@empty" else "@null"
        1, 7 -> "@0x$hex"
        2, 8 -> "?0x$hex"
        3 -> {
            unknown()
            "[invalid string 0x$hex]"
        }
        4 -> float.toString()
        5, 6 -> {
            val units = if (type == 5) listOf("px", "dp", "sp", "pt", "in", "mm") else listOf("%", "%p")
            val unit = units.getOrNull(data and 15)
            if (unit != null) {
                val shift = when (data ushr 4 and 3) { 0 -> 0; 1 -> 7; 2 -> 15; else -> 23 }
                val number = (data shr 8).toDouble() * (if (type == 6) 100 else 1) / (1 shl shift)
                return number.toString().removeSuffix(".0") + unit
            }
            unknown()
            "[type=$type data=0x$hex]"
        }
        16 -> data.toString()
        17 -> "0x$hex"
        18 -> (data != 0).toString()
        28 -> "#$hex"
        29 -> "#" + hex.takeLast(6)
        30, 31 -> "#" + hex.filterIndexed { index, _ -> index % 2 == 0 && (type == 30 || index >= 2) }
        else -> {
            unknown()
            "[type=$type data=0x$hex]"
        }
    }
}
