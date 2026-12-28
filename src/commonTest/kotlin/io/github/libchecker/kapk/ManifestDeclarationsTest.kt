package io.github.libchecker.kapk

import io.github.libchecker.kapk.binary.fixtureEntry
import io.github.libchecker.kapk.zip.patch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ManifestDeclarationsTest {
    private suspend fun xml() = fixtureEntry("AndroidManifest.xml", declarationsApk())

    @Test
    fun readsRootApplicationSdkOverlayAndStaticLibraries() = runTest {
        val full = ApkManifest.read(xml(), ManifestQuery.Full).getOrThrow()
        assertEquals("dev.kapk.shared", full.sharedUserId)
        assertEquals(36, full.compileSdkVersion)
        assertEquals(30, full.permissions!!.single().maxSdk)
        assertEquals(":app", full.application!!.process)
        assertEquals(0x01030005, full.application.theme?.reference)
        assertEquals(".Preload", full.application.attributes.android("zygotePreloadName")?.value?.text)
        assertEquals(StaticLibrary("dev.kapk.shared", 3, "01:23:45", listOf("67:89")), full.staticLibraries!!.single())
        assertNull(full.overlay)
        val basic = ApkManifest.read(xml()).getOrThrow()
        assertNull(basic.staticLibraries)
        assertNull(basic.applicationProperties)
        Apk.open(overlayApk()).use {
            val overlay = it.readManifest().getOrThrow().overlay!!
            assertEquals("dev.kapk.target", overlay.targetPackage)
            assertEquals("dev.kapk.category", overlay.category)
            assertEquals(13, overlay.priority)
            assertEquals(true, overlay.isStatic)
            val attributes = it.readManifestAttributes(setOf("targetPackage"), setOf("overlay")).getOrThrow()
            assertEquals(overlay.targetPackage, attributes.single().attributes.single().stringValue)
        }
    }

    @Test
    fun propertiesStayWithTheirOwnerAndMetadataKeepsReferenceSemantics() = runTest {
        val full = ApkManifest.read(xml(), ManifestQuery.Full).getOrThrow()
        val app = full.applicationProperties!!.single()
        assertEquals("android.app.appfunctions", app.name)
        assertEquals("functions.xml, secondary.xml", app.value?.text)
        val service = full.components!!.single { it.kind == ComponentKind.SERVICE }
        assertEquals("android.app.appfunctions.v2", service.properties!!.single().name)
        assertEquals("modern.xml", service.properties.single().effectiveValue?.text)
        assertTrue(full.components.first().properties!!.isEmpty())
        val metadata = full.applicationMetadata!!.associateBy { it.name }
        assertEquals(0x7f020001, metadata.getValue("resource").resourceId)
        assertNull(metadata.getValue("value").resourceId)
        assertEquals(0x7f020001, metadata.getValue("value").effectiveValue?.reference)
        assertEquals(2.5f, metadata.getValue("float").value?.float)
        assertEquals(true, metadata.getValue("boolean").value?.boolean)
        val both = Metadata("two", AndroidValue(16, 12), AndroidValue(1, 42))
        assertEquals(42, both.effectiveValue?.reference)
    }

    @Test
    fun filtersHaveIndependentIconsDataAndEmptyDeclarations() = runTest {
        val components = ApkManifest.read(xml(), ManifestQuery.Full).getOrThrow().components!!
        val activity = components[0]
        assertEquals(0x0108001d, activity.icon?.reference)
        assertEquals(false, activity.exported)
        assertNull(activity.enabled)
        assertEquals(0x7f010000, activity.enabledValue?.reference)
        assertNull(activity.enabledValue?.asBoolean())
        val filters = activity.intentFilters!!
        assertEquals(0x0108009b, filters.first().icon?.reference)
        assertEquals(listOf("dev.kapk.OPEN", "dev.kapk.SHOW"), filters.first().actions)
        assertEquals(listOf("https", "content"), filters.first().schemes)
        assertTrue(filters.last().actions.isEmpty())
        assertNull(filters.last().icon)
        assertTrue(components[1].intentFilters!!.single().actions.isEmpty())
        assertTrue(components[2].intentFilters!!.isEmpty())
        assertEquals(true, AndroidValue(16, -1).asBoolean())
        assertEquals(false, AndroidValue(17, 0).asBoolean())
    }

    @Test
    fun strippedLocaleXmlMatchesByFrameworkIdAndRetainsStringReference() = runTest {
        Apk.open(declarationsApk()).use { apk ->
            val id = apk.readManifest().getOrThrow().application!!.localeConfig!!.reference!!
            val path = apk.resources.resolveString(id).getOrThrow()!!
            val xml = apk.readEntry(path).getOrThrow()
            val config = BinaryXml.localeConfig(xml).getOrThrow()
            assertEquals("en-US", config.defaultLocale?.text)
            assertEquals("en-US", config.locales.first().text)
            assertEquals("fr-CA", apk.resources.resolveString(config.locales.last().reference!!).getOrThrow())
            assertIs<ParseResult.Failure>(BinaryXml.manifestAttributes(xml))
        }
        val falseName = XmlAttribute(XmlName(ANDROID_NAMESPACE, "name"), 0x7f010001, null, AndroidValue(3, 1, "x"))
        assertTrue(!falseName.matchesAndroid("name", 0x01010003))
    }

    @Test
    fun scopedAttributesKeepBadStringKeysAndSkipUndemandedValues() = runTest {
        // The second application field is the label. Its raw spelling is still valid.
        val bad = xml().patch(3124 + 36 + 20 + 16, 0xffffffff)
        val selected = BinaryXml.manifestAttributes(bad, setOf("label"), setOf("application"))
        val label = assertIs<ParseResult.Partial<List<ManifestElement>>>(selected)
            .value.single().attributes.single()
        assertEquals("label", label.name.local)
        assertEquals("Example", label.raw)
        assertNull(label.stringValue)
        val requested = BinaryXml.manifestAttributes(bad, setOf("name", "minSdkVersion")).getOrThrow()
        assertEquals(listOf("manifest", "uses-sdk", "application"), requested.map { it.tag })
        assertEquals(".App", requested.last().attributes.single().value.text)
        assertFailsWith<IllegalArgumentException> { BinaryXml.visit(bad) {} }
        val full = assertIs<ParseResult.Partial<ApkManifest>>(ApkManifest.read(bad, ManifestQuery.Full))
        assertEquals(3, full.value.components!!.size)
        assertIs<ParseResult.Complete<*>>(ApkManifest.read(bad, ManifestQuery.Identity))
    }
}
