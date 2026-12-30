package io.github.libchecker.kapk

import io.github.libchecker.kapk.binary.fixtureEntry
import io.github.libchecker.kapk.zip.patch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlin.test.*

class XmlFormatterTest {
    private val root = XmlName(null, "文")

    @Test fun checkedInputAndRendererAgree() = runTest {
        val xml = fixtureEntry("AndroidManifest.xml", declarationsApk())
        val formatter = XmlFormatter(true)
        BinaryXml.visitChecked(xml, onEvent = formatter::accept).getOrThrow()
        val result = BinaryXml.formatWithTokens(xml).getOrThrow()
        assertEquals(result, formatter.finish().getOrThrow())
        assertEquals(result.text, BinaryXml.format(xml).getOrThrow())
        assertTrue(result.text.startsWith("<manifest"))
        assertTrue(BinaryXml.format(xml.patch(3124 + 36 + 20 + 16, 0xffffffff)).isPartial)
        assertIs<ParseResult.Failure>(BinaryXml.format(xml.copyOf(xml.size - 1)))
        assertEquals(IssueKind.BUDGET, BinaryXml.format(xml, XmlFormatLimits(10)).issues.single().kind)
        assertTrue(BinaryXml.format(xml, XmlFormatLimits(maxTokens = 0)).isComplete)
        assertEquals(IssueKind.BUDGET, BinaryXml.formatWithTokens(xml, XmlFormatLimits(maxTokens = 0)).issues.single().kind)
    }

    @Test fun lateTextAndCommentsPreserveWhitespaceAndTokenOffsets() {
        val result = XmlFormatter(true).apply {
            start(root, listOf(XmlName(null, "a") to "\"&\t"))
            start(root)
            end(root)
            text(" 🙂<& ")
            comment("注")
            start(root, empty = false)
            end(root)
            end(root)
        }.finish().getOrThrow()
        assertEquals("<文 a=\"&quot;&amp;&#9;\"><文 /> 🙂&lt;&amp; <!--注--><文></文></文>", result.text)
        var last = 0
        val slices = result.tokens.map {
            assertTrue(last <= it.start && it.start < it.endExclusive)
            last = it.endExclusive
            result.text.substring(it.start, last)
        }
        assertEquals(listOf("文", "a", "&quot;&amp;&#9;", "文", " 🙂&lt;&amp; ", "<!--注-->", "文", "文", "文"), slices)
    }

    @Test fun scopesAndTypedValues() {
        val child = XmlName("b", "x")
        val result = XmlFormatter(true).apply {
            namespace("p", "a", true)
            start(XmlName("a", "x"))
            namespace("p", "b", true)
            start(child, listOf(XmlName("a", "k") to "v"))
            end(child)
            namespace("p", "b", false)
            accept(XmlEvent.Start(root, listOf(1 to 7, 18 to 1, 5 to 513, 6 to 256, 28 to -1, 99 to 8)
                .map { (t, d) -> XmlAttribute(XmlName(null, "a$t"), null, null, AndroidValue(t, d)) }, 1, 0))
            end(root)
            end(XmlName("a", "x"))
            namespace("p", "a", false)
        }.finish()
        assertTrue(result.isPartial)
        val text = result.valueOrNull()!!.text
        for (part in listOf("xmlns:p=\"b\"", "xmlns:ns1=\"a\"", "ns1:k", "@0x00000007", "true", "2dp", "100%", "#ffffffff", "type=99")) {
            assertTrue(part in text, text)
        }
    }

    @Test fun rejectsBrokenEventsAndPropagatesCancellation() {
        assertIs<ParseResult.Failure>(XmlFormatter().apply { start(root) }.finish())
        assertIs<ParseResult.Failure>(XmlFormatter().apply { start(root, empty = true); text("x"); end(root) }.finish())
        assertFailsWith<CancellationException> { XmlFormatter { throw CancellationException("stop") }.start(root) }
    }

    @Test fun arbitraryRootAndEscapingBudget() = runTest {
        val bytes = fixtureEntry("res/xml/icon.xml")
        val xml = BinaryXml.format(bytes).getOrThrow()
        assertTrue(xml.startsWith("<vector"))
        assertEquals(xml, BinaryXml.formatWithTokens(bytes).getOrThrow().text)
        val over = XmlFormatter(limits = XmlFormatLimits(maxChars = 20)).apply {
            start(root)
            text("&&&&")
            end(root)
        }
        assertEquals(IssueKind.BUDGET, over.finish().issues.single().kind)
        val bad = XmlFormatter().apply {
            start(root)
            // Kotlin/JS can fold an isolated surrogate literal into "?" in the emitted module.
            val unpaired = charArrayOf(0xd800.toChar()).concatToString()
            assertEquals(0xd800, unpaired.single().code)
            text(unpaired)
            end(root)
        }
        assertEquals(IssueKind.MALFORMED, bad.finish().issues.single().kind)
    }

    @Test fun defaultNamespaceDoesNotQualifyAttributesOrUnqualifiedChildren() {
        val outer = XmlName("urn:outer", "outer")
        val xml = XmlFormatter().apply {
            namespace(null, "urn:outer", true)
            namespace("ns1", "urn:other", true)
            start(outer, listOf(XmlName("urn:outer", "a") to "1", XmlName(null, "b") to "2"))
            start(root)
            end(root)
            end(outer)
            namespace("ns1", "urn:other", false)
            namespace(null, "urn:outer", false)
        }.finish().getOrThrow()
        assertTrue(xml.tokens.isEmpty())
        assertTrue("ns2:a=\"1\"" in xml.text)
        assertTrue("<文 xmlns=\"\" />" in xml.text)
    }
}
