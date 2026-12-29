package io.github.libchecker.kapk.binary

import io.github.libchecker.kapk.ANDROID_NAMESPACE
import io.github.libchecker.kapk.ApkManifest
import io.github.libchecker.kapk.BinaryXml
import io.github.libchecker.kapk.ManifestQuery
import io.github.libchecker.kapk.io.BinaryReader
import io.github.libchecker.kapk.valueBits
import io.github.libchecker.kapk.XmlEvent
import io.github.libchecker.kapk.XmlName
import io.github.libchecker.kapk.baseApk
import io.github.libchecker.kapk.io.BudgetExceeded
import io.github.libchecker.kapk.io.ReadBudget
import io.github.libchecker.kapk.io.ReadSession
import io.github.libchecker.kapk.io.withFixture
import io.github.libchecker.kapk.zip.ZipArchive
import io.github.libchecker.kapk.zip.patch
import io.github.libchecker.kapk.zip.u16
import io.github.libchecker.kapk.zip.u32
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

internal suspend fun fixtureEntry(path: String, bytes: ByteArray = baseApk()): ByteArray {
    var result = byteArrayOf()
    withFixture(bytes) { source ->
        ReadSession(source, ReadBudget(65536, 65536)).use {
            val zip = ZipArchive.open(it.root)
            result = zip.readBytes(zip.index().find(path)!!, 65536)
        }
    }
    return result
}

class BinaryXmlTest {
    @Test fun xmlPoolPreservesBomSurrogatesAndLongStrings() {
        for (text in listOf("", "\uFEFFx", "\uFFFD", "\uD800x\uDC00", "😀", "A".repeat(4097))) {
            val data = u16(text.length) + ByteArray(text.length * 2) { i ->
                (text[i / 2].code ushr (8 * (i % 2))).toByte()
            } + u16(0)
            val bytes = u16(1) + u16(28) + u32(32L + data.size) + u32(1) + u32(0) +
                u32(0) + u32(32) + u32(0) + u32(0) + data
            val reader = io.github.libchecker.kapk.io.BinaryReader(bytes)
            assertEquals(text, XmlStringPool(reader, 28) {}.get(0))
        }
    }

    @Test
    fun matchesAapt2ManifestTree() = runTest {
        val events = mutableListOf<XmlEvent>()
        BinaryXml.visit(fixtureEntry("AndroidManifest.xml")) { events.add(it) }
        val ns = events.first() as XmlEvent.Namespace
        assertEquals(ANDROID_NAMESPACE, ns.uri)
        assertEquals("android", ns.prefix)
        assertTrue(ns.opening)
        assertEquals(false, (events.last() as XmlEvent.Namespace).opening)
        val starts = events.filterIsInstance<XmlEvent.Start>()
        assertEquals(17, starts.size)
        assertEquals(starts.size, events.filterIsInstance<XmlEvent.End>().size)
        val root = starts.first()
        assertEquals(0, root.depth)
        assertEquals(XmlName(null, "manifest"), root.name)
        val version = root.attributes.single { it.name.local == "versionCode" }
        assertEquals(ANDROID_NAMESPACE, version.name.namespace)
        assertEquals(0x0101021b, version.resourceId)
        assertEquals(42, version.value.integer)
        assertNull(version.raw)
        val pkg = root.attributes.single { it.name.local == "package" }
        assertEquals("dev.kapk.fixture", pkg.raw)
        assertEquals(pkg.raw, pkg.value.text)
        val app = starts.single { it.name.local == "application" }
        assertEquals(1, app.depth)
        assertEquals(false, app.attributes.single { it.name.local == "debuggable" }.value.boolean)
        assertEquals(0x7f020001, app.attributes.single { it.name.local == "label" }.value.reference)
    }

    @Test
    fun acceptsOnlyCompleteFixedWidthHexAttributesWithAnOmittedSize() = runTest {
        val xml = fixtureEntry("AndroidManifest.xml")
        val at = 2176 + 36 + 12 // versionCode Res_value in the first 20-byte attribute.
        val hex = xml.patch(at, 0, 2).patch(at + 3, 0x11, 1)
        val full = ApkManifest.read(hex, ManifestQuery.Full).getOrThrow()
        assertEquals(8589934634L, full.identity.versionCode)
        val version = full.rootAttributes!!.single { it.name.local == "versionCode" }
        assertEquals(0x11, version.value.type)
        assertEquals(42, version.value.integer)
        for (bad in listOf(
            hex.patch(at, 7, 2), hex.patch(at, 9, 2), hex.patch(at + 2, 1, 1), hex.patch(at + 3, 3, 1),
            hex.patch(at + 3, 1, 1), hex.patch(at + 3, 0x10, 1),
        )) {
            assertFailsWith<IllegalArgumentException> { BinaryXml.visit(bad) {} }
        }
        val value = hex.copyOfRange(at, at + 8)
        assertFailsWith<IllegalArgumentException> { BinaryReader(value).valueBits() }
        for (length in listOf(7, 9)) {
            assertFailsWith<IllegalArgumentException> { BinaryReader(value.copyOf(length)).valueBits(xmlAttribute = true) }
        }
    }

    @Test
    fun skipsPaddingAndUnselectedAttributesWithoutReadingAcrossStrides() = runTest {
        val xml = fixtureEntry("AndroidManifest.xml")
        val root = 2176
        val cursor = BinaryReader(xml)
        cursor.seek(root + 28)
        val count = cursor.readU16Le()
        val first = root + 36
        val body = (0 until count).fold(byteArrayOf()) { bytes, i ->
            bytes + xml.copyOfRange(first + i * 20, first + (i + 1) * 20) + u32(0xffffffff)
        }
        val padded = (xml.copyOfRange(0, first) + body + xml.copyOfRange(first + count * 20, xml.size))
            .patch(4, xml.size + 4L * count)
            .patch(root + 4, cursor.u32At(root + 4) + 4L * count)
            .patch(root + 26, 24, 2)
        suspend fun selected(bytes: ByteArray): List<XmlEvent> = buildList {
            BinaryXml.visit(bytes, include = { _, _, attr -> attr.local != "versionCode" }) { add(it) }
        }
        assertEquals(selected(xml), selected(padded))
        assertEquals(selected(xml), selected(padded.patch(first + 12, 13, 2)))
        BinaryXml.visit(padded.patch(first + 12, 12, 2)) {}
        for (size in listOf(0L, 13L)) {
            val invalid = padded.patch(first + 12, size, 2)
            assertFailsWith<IllegalArgumentException> { BinaryXml.visit(invalid) {} }
        }
    }

    @Test
    fun decodesUtf8PoolAndPreservesRawDataBits() = runTest {
        val starts = mutableListOf<XmlEvent.Start>()
        BinaryXml.visit(fixtureEntry("res/xml/icon.xml")) { if (it is XmlEvent.Start) starts += it }
        assertEquals(listOf("vector", "path"), starts.map { it.name.local })
        val color = starts[1].attributes.single { it.name.local == "fillColor" }.value
        assertEquals(0xff123456.toInt(), color.data)
        assertEquals(5, starts[0].attributes.single { it.name.local == "width" }.value.type)
    }

    @Test
    fun projectionSkipsUndemandedValuesAndPropagatesCancellation() = runTest {
        val xml = fixtureEntry("res/xml/icon.xml")
        val values = mutableListOf<String>()
        BinaryXml.visit(xml, { _, _, attr -> attr.local == "pathData" }) {
            if (it is XmlEvent.Start) values.addAll(it.attributes.mapNotNull { a -> a.value.text })
        }
        assertEquals(listOf("M0,0L24,24"), values)
        assertFailsWith<CancellationException> { BinaryXml.visit(xml) { throw CancellationException() } }
    }

    @Test
    fun rejectsMalformedLengthsStridesIndicesAndUnbalancedElements() = runTest {
        val xml = fixtureEntry("res/xml/icon.xml")
        // Offsets from the generated fixture's string pool, start tag and end tag.
        for (bad in listOf(
            xml.copyOf(10), xml.patch(12, 0), xml.patch(296 + 16 + 10, 0, 2),
            xml.patch(296 + 16 + 12, 65535, 2), xml.patch(296 + 16 + 4, -2),
            xml.patch(488 + 16 + 4, 0), xml.patch(296 + 36 + 12, 3, 2),
        )) {
            assertFailsWith<IllegalArgumentException> { BinaryXml.visit(bad) {} }
        }
        assertFailsWith<BudgetExceeded> { BinaryXml.visit(xml.patch(16, 200000)) {} }
    }

    @Test
    fun optionalValidationChecksUnusedStringsAndStyleTerminators() {
        // Two UTF-8 strings, one style slot and a single-element tree using only index 0.
        val text = byteArrayOf(1, 1, 97, 0, 1, 1, 98, 0)
        val style = u32(1) + u32(0) + u32(0) + u32(-1)
        val pool = u16(1) + u16(28) + u32(64) + u32(2) + u32(1) + u32(256) +
            u32(40) + u32(48) + u32(0) + u32(4) + u32(0) + text + style
        val start = u16(0x102) + u16(16) + u32(36) + u32(1) + u32(-1) + u32(-1) + u32(0) +
            u16(20) + u16(20) + ByteArray(8)
        val end = u16(0x103) + u16(16) + u32(24) + u32(1) + u32(-1) + u32(-1) + u32(0)
        val xml = u16(3) + u16(8) + u32(132) + pool + start + end
        fun valid(input: ByteArray) = BinaryXml.visitElements(input, validateStringPool = true) { null }.isComplete
        assertTrue(valid(xml))
        assertTrue(valid(xml.patch(8 + 36, -1)))
        for (bytes in listOf(
            xml.patch(8 + 32, 8), xml.patch(8 + 47, 7, 1), xml.patch(8 + 36, 20),
            xml.patch(8 + 48, 2), xml.patch(8 + 60, 0),
        )) {
            assertTrue(BinaryXml.visitElements(bytes) { null }.isComplete)
            assertTrue(!valid(bytes))
        }
    }

    @Test
    fun supportsBothLongLengthEncodingsAndChecksTerminators() = runTest {
        suspend fun pool(data: ByteArray, flags: Long): StringPool {
            val bytes = u16(1) + u16(28) + u32(32L + data.size) + u32(1) + u32(0) +
                u32(flags) + u32(32) + u32(0) + u32(0) + data
            return StringPool.read(Chunk.read(bytes.binaryInput(), 0, bytes.size.toLong()))
        }
        val text = "é".repeat(130)
        val data = byteArrayOf(-128, -126, -127, 4) + text.encodeToByteArray()
        assertEquals(text, pool(data + byteArrayOf(0), 256).get(0))
        assertFailsWith<IllegalArgumentException> { pool(data + byteArrayOf(1), 256).get(0) }
        val long = u16(0x8000) + u16(32768) + ByteArray(65536) { if (it % 2 == 0) 65 else 0 } + u16(0)
        assertEquals("A".repeat(32768), pool(long, 0).get(0))
    }
}
