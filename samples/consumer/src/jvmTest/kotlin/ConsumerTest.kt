package dev.kapk.sample

import io.github.libchecker.kapk.*
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.test.runTest
import kotlin.test.*

private fun zip(vararg entries: Pair<String, ByteArray>): ByteArray {
    val output = ByteArrayOutputStream()
    ZipOutputStream(output).use { zip ->
        for ((name, bytes) in entries) {
            zip.putNextEntry(ZipEntry(name))
            zip.write(bytes)
            zip.closeEntry()
        }
    }
    return output.toByteArray()
}

class ConsumerTest {
    @Test fun borrowedStreamMatchesArrayAndFile() = runTest {
        val raw = elf64Fixture()
        val poll = { Unit }
        val fromBytes = Elf.withDetails(raw, checkCancelled = poll) { it.layoutEvidence() }
        raw.inputStream().use {
            assertEquals(fromBytes, Elf.layoutEvidence(it, raw.size.toLong(), checkCancelled = poll))
        }
        val file = File.createTempFile("kapk-stream", ".so")
        try {
            file.writeBytes(raw)
            val fromFile = Elf.withDetails(file, checkCancelled = poll) { it.recoverSymbols { true } }
            file.inputStream().use { stream ->
                val result = Elf.withDetails(stream, size = null, options = ApkOptions(maxBufferBytes = 512),
                    temporaryDirectory = file.parentFile, checkCancelled = poll) { view ->
                    view.recoverNeeded().flatMap { view.recoverSymbols { true } }
                }
                assertEquals(fromFile, result)
            }
        } finally {
            file.delete()
        }
    }

    @Test fun formattedXmlAndScopedElfUsePublicTypes() = runTest {
        Apk.open(baseApk()).use { apk ->
            val xml = apk.readEntry("AndroidManifest.xml").getOrThrow()
            assertEquals(BinaryXml.format(xml).getOrThrow(), BinaryXml.formatWithTokens(xml).getOrThrow().text)
        }
        val symbols = mutableListOf<ElfSymbol>()
        val visitor = ElfSymbolVisitor { symbols.add(it) }
        val expected = Elf.visitSymbols(elf64Fixture(), visitor).getOrThrow()
        assertTrue(symbols.isNotEmpty())
        val selected = mutableListOf<ElfSymbol>()
        val prefix = symbols.first { it.name.isNotEmpty() }.name.take(1)
        val filtered = Elf.visitSymbols(elf64Fixture(), object : ElfSymbolVisitor {
            override fun namePrefixes() = listOf(prefix)
            override fun symbol(symbol: ElfSymbol) = selected.add(symbol)
        })
        assertEquals(expected, filtered.getOrThrow())
        assertEquals(symbols.filter { it.name.startsWith(prefix) }, selected)
        Apk.open(zip("demo.so" to elf64Fixture())).use { apk ->
            val entry = apk.entries().getOrThrow().single()
            val layout = apk.elfLayoutEvidence(entry).getOrThrow()
            assertEquals(apk.elfLayout(entry).getOrThrow().minLoadAlignment, layout.minDeclaredLoadAlignment)
            val recovered = apk.withElfDetails(entry) { view ->
                assertEquals(layout, view.layoutEvidence().getOrThrow())
                view.recoverNeeded().flatMap { view.recoverSymbols { true } }
            }
            assertEquals(expected, recovered.getOrThrow())
            val summary = apk.withElfDetails(entry) { view ->
                view.needed().flatMap { names ->
                    assertEquals(2, names.size)
                    view.visitSymbols { true }
                }
            }
            assertEquals(expected, summary.getOrThrow())
        }
    }

    @Test fun selectedEntriesUseOnlyThePublicApi() = runTest {
        val bytes = zip("assets/a.so" to byteArrayOf(1, 2, 3), "lib/x86/demo.so" to byteArrayOf(4))
        Apk.open(bytes, ApkOptions(selective = true)).use { apk ->
            val file = apk.entriesWithPrefix("assets/").getOrThrow().single()
            assertEquals(file.name, apk.entriesWithSuffix(".so", "assets/").getOrThrow().single().name)
            assertContentEquals(byteArrayOf(1, 2), apk.readEntryPrefix(file, 2).getOrThrow())
            assertEquals(2, apk.nativeLibraryEntries(NativeLibraryScope.ALL).getOrThrow().size)
            assertTrue(apk.dataOffsets(listOf(file)).getOrThrow().getValue(file) > 0)
            assertEquals(IssueKind.MALFORMED, apk.elf(file).issues.single().kind)
            assertEquals(IssueKind.MALFORMED, apk.elfLayout(file).issues.single().kind)
            assertTrue(libraryLayouts(apk, "arm64-v8a").isEmpty())
        }
    }

    @Test fun legacyZipStream() = runTest {
        val output = ByteArrayOutputStream()
        val payload = ByteArray(150000) { (it * 11).toByte() }
        ZipOutputStream(output, Charsets.ISO_8859_1).use { zip ->
            zip.putNextEntry(ZipEntry("café.txt"))
            zip.write(payload)
        }
        val file = File.createTempFile("kapk-legacy", ".zip")
        try {
            file.writeBytes(output.toByteArray())
            KapkZipFile(file, Charsets.ISO_8859_1).use { zip ->
                val entry = assertNotNull(zip.getEntry("café.txt"))
                assertTrue(zip.dataOffset(entry) > 0)
                zip.getInputStream(entry).use { assertContentEquals(payload, it.readBytes()) }
            }
            Apk.open(file, ApkOptions(maxBufferBytes = 32)).use { apk ->
                val entry = apk.entries().getOrThrow().single()
                assertEquals("café.txt", entry.nameOrDecode(Charsets.ISO_8859_1))
                assertEquals(0, firstByte(apk, entry))
                apk.openInputStream(entry).use { assertContentEquals(payload, it.readBytes()) }
            }
        } finally {
            file.delete()
        }
    }

    @Test fun rawAssetBlock() {
        val packed = byteArrayOf(0x30, 1, 2, 3)
        val target = ByteArray(3)
        Lz4Block.decodeInto(packed, target)
        val prefix = ByteArray(2)
        packed.inputStream().readLz4Block(packed.size, target.size, 1, prefix)
        assertContentEquals(target.copyOfRange(1, 3), prefix)
    }

    @Test fun borrowedStringPool() = runTest {
        val data = annotatedDex()
        val source = object : RandomAccessSource {
            override val size = data.size.toLong()
            override suspend fun readAt(offset: Long, count: Int) =
                data.copyOfRange(offset.toInt(), offset.toInt() + count)
        }
        suspend fun lookup(view: DexStringView): String? =
            view.stringAt(checkNotNull(view.findString("Lkotlin/Metadata;").getOrThrow())).getOrThrow()
        Dex.openStrings(source, inputBytes = 1024).getOrThrow().use { strings ->
            assertEquals("Lkotlin/Metadata;", lookup(strings))
            Dex.openOrThrow(data).use { assertEquals(lookup(it.strings), lookup(strings)) }
        }
    }

    @Test fun classProjections() = runTest {
        Dex.visitFiles(annotatedDex()) { view ->
            var observed = false
            view.visitClassIntArrays("Lkotlin/Metadata;", "mv") { owner, values ->
                assertEquals("Ldev/kapk/fixture/MetadataSample;", owner)
                assertContentEquals(intArrayOf(2, 3, 0), values)
                observed = true
            }.getOrThrow()
            assertTrue(observed)
            DexFileVisit.CONTINUE
        }.getOrThrow()
    }

    @Test fun borrowedEntryAndXmlVisitors() = runTest {
        val data = annotatedDex()
        Apk.open(zip("payload.bin" to data)).use { archive ->
            val selected = archive.entries().getOrThrow().single()
            val file = archive.dexFiles(selected).getOrThrow().single()
            assertTrue(archive.visitDexClasses(selected) { _, _, _ -> DexFileVisit.STOP }.getOrThrow().stopped)
            archive.visitDexFiles(selected) { source, view ->
                assertEquals(file, source)
                assertEquals(data.size.toLong(), view.containerSize)
                val query = dexScanQuery { group("marker") { string("marker") } }
                val result = view.scan(query, resolveAtUse = true) { i, n -> assertTrue(i in 0 until n) }
                assertTrue("marker" in result.getOrThrow().matches)
                DexFileVisit.CONTINUE
            }.getOrThrow()
        }
        Dex.visitFiles(data + ByteArray(64), byteCount = data.size) { view ->
            var count = 0
            view.visitAnnotations { count++ }.getOrThrow()
            assertTrue(count > 0)
            DexFileVisit.CONTINUE
        }.getOrThrow()
        val xml = Apk.open(baseApk()).use { it.readEntry("AndroidManifest.xml").getOrThrow() }
        var pkg: String? = null
        BinaryXml.visitElements(xml, validateStringPool = true) { root ->
            assertEquals(XmlName(null, "manifest"), root)
            object : XmlElementVisitor {
                override fun attribute(attribute: XmlAttribute) {
                    if (attribute.name.local == "package") pkg = attribute.stringValue
                }
            }
        }.getOrThrow()
        assertEquals("dev.kapk.fixture", pkg)
        BinaryXml.visitChecked(xml, XmlName(null, "manifest")) {}.getOrThrow()
    }

    @Test fun archiveAndResults() = runTest {
        val bytes = baseApk()
        val app = summary(bytes, "fr").getOrThrow()
        assertEquals("dev.kapk.fixture", app.packageName)
        assertEquals("Application", app.label)
        val info = overview(bytes, "fr").getOrThrow()
        assertEquals(app.label, info.applicationLabel)
        assertEquals(app.packageName, info.identity.packageName)
        assertEquals(3, info.entryCount)
        assertEquals(2, app.permissions.size)
        assertEquals(app.packageName, Apk.identity(bytes).getOrThrow().packageName)
        assertIs<ParseResult.Failure>(summary(byteArrayOf(), "fr"))
        Apk.open(bytes).use { apk ->
            val full = apk.readManifest(ManifestQuery.Full).getOrThrow()
            val resources: ResourceResolver = apk.resources
            assertEquals(app.label, resources.resolveString(full.application?.label, "fr").getOrThrow())
            assertEquals("res/xml/icon.xml", apk.applicationIconPath().getOrThrow())
            assertTrue(apk.containsEntry("AndroidManifest.xml").getOrThrow())
            assertNull(streamDex(apk) { fail() })
        }
    }

    @Test fun streamAndScanOneArchive() = runTest {
        val bytes = annotatedDex()
        Apk.open(zip("classes.dex" to bytes)).use { apk ->
            val output = ByteArrayOutputStream()
            assertNotNull(streamDex(apk) { output.write(it) })
            assertContentEquals(bytes, output.toByteArray())
            val hits = evidence(apk).getOrThrow().files.single().result
            assertEquals("Ldev/kapk/fixture/Calls;", hits.matches.getValue("loader").owner)
            assertEquals(3, hits.strings.size)
            assertEquals(setOf("mv"), hits.annotations.single().elements.keys)
            assertTrue(apk.hasClass("dev.kapk.fixture.Calls").getOrThrow())
            apk.openDex().getOrThrow().use { assertEquals(3, callers(it).size) }
        }
    }

    @Test fun desktopParallelScan() = runTest {
        val bytes = zip("classes.dex" to annotatedDex(), "classes2.dex" to annotatedDex())
        Apk.open(bytes).use { apk ->
            val plan = dexScanQuery { stringPrefix("~~R8") }
            assertEquals(apk.scanDex(plan), apk.scanDexParallel(plan))
            assertEquals(2, apk.scanDexParallel { stringPrefix("~~R8") }.getOrThrow().files.size)
        }
    }

    @Test fun splitResolutionAndFileOverloads() = runTest {
        val bytes = zip("base.apk" to baseApk(), "split_ca.apk" to canadaApk())
        assertTrue(libraries(bytes).getOrThrow().isEmpty())
        val file = File.createTempFile("consumer-", ".apks")
        try {
            file.writeBytes(bytes)
            val value = Apk.withSet(file) { it.resources.resolve(0x7f020003, "fr-CA") }.getOrThrow()
            assertEquals("config.fr_rCA", value?.splitName)
            assertEquals("Titre", value?.value?.text)
            assertEquals("Application", Apk.withSet(file.path) { it.applicationLabel("fr") }.getOrThrow())
        } finally {
            file.delete()
        }
    }
}
