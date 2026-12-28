package io.github.libchecker.kapk

import androidx.test.platform.app.InstrumentationRegistry
import io.github.libchecker.kapk.io.FileArchiveSource
import io.github.libchecker.kapk.io.ReadBudget
import io.github.libchecker.kapk.io.ReadSession
import io.github.libchecker.kapk.zip.ZipArchive
import kotlinx.coroutines.test.runTest
import okio.FileSystem
import okio.Path.Companion.toPath
import org.xmlpull.v1.XmlPullParser
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AndroidXmlTest {
    @Test
    fun installedManifestAgreesWithAndroidResourceParser() = runTest {
        val context = InstrumentationRegistry.getInstrumentation().context
        val path = context.applicationInfo.sourceDir.toPath()
        val tags = mutableListOf<XmlEvent.Start>()
        FileArchiveSource(FileSystem.SYSTEM, path).use { source ->
            ReadSession(source, ReadBudget(4_000_000, 1_000_000)).use { session ->
                val zip = ZipArchive.open(session.root)
                val bytes = zip.readBytes(zip.index().find("AndroidManifest.xml")!!, 1_000_000)
                BinaryXml.visit(bytes) { if (it is XmlEvent.Start) tags += it }
            }
        }
        var count = 0
        context.assets.openXmlResourceParser("AndroidManifest.xml").use { parser ->
            while (parser.next() != XmlPullParser.END_DOCUMENT) {
                if (parser.eventType != XmlPullParser.START_TAG) continue
                val tag = tags[count++]
                assertEquals(parser.depth - 1, tag.depth)
                assertEquals(parser.name, tag.name.local)
                assertEquals(parser.attributeCount, tag.attributes.size)
                for ((index, attr) in tag.attributes.withIndex()) {
                    assertEquals(parser.getAttributeName(index), attr.name.local)
                    assertEquals(parser.getAttributeNamespace(index).orEmpty(), attr.name.namespace.orEmpty())
                    assertEquals(parser.getAttributeNameResource(index), attr.resourceId ?: 0)
                }
            }
        }
        assertTrue(count > 0)
        assertEquals(count, tags.size)
    }
}
