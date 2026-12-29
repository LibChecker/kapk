package io.github.libchecker.kapk

import io.github.libchecker.kapk.binary.fixtureEntry
import io.github.libchecker.kapk.zip.patch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlin.test.*

class CheckedXmlTest {
    private val manifest = XmlName(null, "manifest")

    @Test fun validatesRootAndRetainsEventsAfterAnInvalidOptionalString() = runTest {
        val bytes = fixtureEntry("AndroidManifest.xml", declarationsApk())
        val events = mutableListOf<XmlEvent>()
        val strict = mutableListOf<XmlEvent>()
        BinaryXml.visit(bytes) { strict += it }
        BinaryXml.visitChecked(bytes, manifest) { events += it }.getOrThrow()
        assertEquals(strict, events)
        val wrong = BinaryXml.visitChecked(bytes, XmlName("other", "manifest")) {
            assertFalse(it is XmlEvent.Start)
        }
        assertEquals(IssueKind.MALFORMED, assertIs<ParseResult.Failure>(wrong).issue.kind)
        val bad = bytes.patch(3124 + 36 + 20 + 16, 0xffffffff)
        events.clear()
        val result = BinaryXml.visitChecked(bad, manifest) { events += it }
        assertTrue(result.isPartial)
        assertEquals(IssueKind.MALFORMED, result.issues.single().kind)
        val app = events.filterIsInstance<XmlEvent.Start>().single { it.name.local == "application" }
        val label = assertNotNull(app.attributes.android("label"))
        assertEquals("Example", label.raw)
        assertNull(label.stringValue)
        assertTrue(events.any { it is XmlEvent.End && it.name == manifest })
        BinaryXml.visitChecked(bad, manifest, { _, _, name -> name.local != "label" }) {}.getOrThrow()
        assertIs<ParseResult.Failure>(BinaryXml.visitChecked(bytes.copyOf(bytes.size - 1)) {})
    }

    @Test fun doesNotTurnClientErrorsIntoParseIssues() = runTest {
        val xml = fixtureEntry("AndroidManifest.xml")
        val expected = IllegalArgumentException("visitor")
        assertSame(expected, assertFailsWith<IllegalArgumentException> {
            BinaryXml.visitChecked(xml) { throw expected }
        })
        assertSame(expected, assertFailsWith<IllegalArgumentException> {
            BinaryXml.visitChecked(xml, include = { _, _, _ -> throw expected }) {}
        })
        assertFailsWith<CancellationException> {
            BinaryXml.visitChecked(xml) { throw CancellationException("stop") }
        }
    }

    @Test fun elementProjectionSkipsUnselectedSubtreesAndPreservesTypedValues() = runTest {
        val xml = fixtureEntry("AndroidManifest.xml", declarationsApk())
        val values = mutableListOf<XmlAttribute>()
        val ends = mutableListOf<String>()
        val application = object : XmlElementVisitor {
            override fun attribute(attribute: XmlAttribute) { values += attribute }
            override fun end() { ends += "application" }
        }
        val root = object : XmlElementVisitor {
            override fun child(name: XmlName) = application.takeIf { name == XmlName(null, "application") }
            override fun end() { ends += "manifest" }
        }
        val result = BinaryXml.visitElements(xml) { name ->
            assertEquals(manifest, name)
            root
        }
        assertTrue(result.isComplete)
        assertEquals(listOf("application", "manifest"), ends)
        assertEquals(ApkManifest.read(xml).getOrThrow().application!!.attributes, values)
        val bad = xml.patch(3124 + 36 + 20 + 16, 0xffffffff)
        assertTrue(BinaryXml.visitElements(bad) { null }.isComplete)
        assertTrue(BinaryXml.visitElements(bad) { root }.isPartial)
        assertNull(values.last { it.name.local == "label" }.stringValue)
        val failure = IllegalArgumentException("invalid root")
        assertSame(failure, assertFailsWith<IllegalArgumentException> { BinaryXml.visitElements(xml) { throw failure } })
        assertFailsWith<CancellationException> {
            BinaryXml.visitElements(xml, { throw CancellationException() }) { root }
        }
    }
}
