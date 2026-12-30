package io.github.libchecker.kapk

import io.github.libchecker.kapk.binary.fixtureEntry
import kotlinx.coroutines.test.runTest
import org.xml.sax.InputSource
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.Test
import kotlin.test.assertEquals

class XmlReaderTest {
    @Test fun parsesFormattedDocumentWithNamespaces() = runTest {
        val parser = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder()
        val bytes = fixtureEntry("AndroidManifest.xml", declarationsApk())
        val xml = BinaryXml.format(bytes).getOrThrow()
        val root = parser.parse(InputSource(xml.reader())).documentElement
        assertEquals("manifest", root.localName)
        assertEquals("Example", root.getElementsByTagName("application").item(0).attributes
            .getNamedItemNS(ANDROID_NAMESPACE, "label").nodeValue)
        val name = XmlName("urn:test", "tag")
        val mixed = XmlFormatter().apply {
            namespace(null, "urn:test", true)
            start(name, listOf(XmlName(null, "k") to "<&\n"))
            text("文<&🙂")
            end(name)
            namespace(null, "urn:test", false)
        }.finish().getOrThrow()
        val tag = parser.parse(InputSource(mixed.text.reader())).documentElement
        assertEquals(name.namespace, tag.namespaceURI)
        assertEquals("<&\n", tag.getAttribute("k"))
        assertEquals("文<&🙂", tag.textContent)
    }
}
