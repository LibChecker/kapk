package io.github.libchecker.kapk

import io.github.libchecker.kapk.binary.binaryInput
import io.github.libchecker.kapk.zip.ZipFixture
import io.github.libchecker.kapk.zip.patch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val PKG = "Ldev/kapk/fixture/"
private const val CALLER = "${PKG}Calls;"
private val target = DexMethodPattern(CALLER, "used", listOf("Ljava/lang/String;"))
private val both = DexClassFilter(strings = setOf("split-marker"), methods = setOf(target))
private val version = DexAnnotationQuery(types = setOf("Lkotlin/Metadata;"), elements = setOf("mv"))

private fun group(filter: DexClassFilter) = DexScanQuery(groups = mapOf("query" to listOf(filter)))

class DexScanTest {
    @Test
    fun combinesAnnotationsPrefixesExactStringsAndGroupsWithoutASecondInflation() = runTest {
        val bytes = annotatedDex()
        val f = ZipFixture(member("classes.dex", bytes, true))
        Apk.open(f.bytes, ApkOptions(outputBytes = bytes.size.toLong())).use { apk ->
            val query = DexScanQuery(
                groups = mapOf(
                    "both" to listOf(both),
                    "marker" to listOf(DexClassFilter(owner = CALLER, strings = setOf("marker"))),
                    "class" to listOf(DexClassFilter(ownerPrefix = "${PKG}Metadata")),
                    "unused" to listOf(DexClassFilter(methods = setOf(target.copy(parameters = listOf("J"))))),
                    "poolOnly" to listOf(DexClassFilter(strings = setOf("~~R8{\"version\":\"8.9.0\"}"))),
                ),
                annotations = version, stringPrefixes = setOf("~~R8", "~~R8{"), maxPrefixMatchChars = 48,
                poolStrings = setOf("marker", "not-in-pool"),
            )
            val result = apk.scanDex(query).getOrThrow()
            assertEquals(DexFilesVisited(1, 1, false), result.visited)
            val scan = result.files.single().result
            assertEquals(setOf("both", "marker", "class"), scan.matches.keys)
            assertEquals(3, scan.strings.size)
            assertEquals(1, scan.annotations.size)
            assertEquals(result.files.single().file.header.classes, scan.traversal.classes)
            assertEquals(0L, apk.session.budget.outputLeft)
            val hit = scan.matches.getValue("both")
            assertEquals("${PKG}Both;", hit.owner)
            assertTrue(hit.stringUse!!.methodIndex != hit.methodUse!!.methodIndex)
        }
    }

    @Test
    fun noEvidenceIsCombinedAcrossClassesOrLogicalFiles() = runTest {
        val query = DexScanQuery(groups = mapOf(
            "both" to listOf(both.copy(ownerPrefix = "${PKG}String"), both.copy(ownerPrefix = "${PKG}CallOnly")),
        ))
        Dex.open(annotatedDex()).getOrThrow().use {
            assertTrue(it.scan(query).getOrThrow().matches.isEmpty())
        }
        // Same class and table IDs in each DEX, but each file contains only half the evidence.
        val dex = annotatedDex()
        val body = Dex.open(dex).getOrThrow().use { it.body("invoke") }
        val start = body.code!!.offset.toInt() + 16
        val noCall = dex.patch(start + 4, 0, 4).patch(start + 8, 0, 2)
        val noString = dex.patch(start, 0)
        val f = ZipFixture(member("classes.dex", noCall), member("classes2.dex", noString, true))
        Apk.open(f.bytes).use {
            val rule = both.copy(owner = CALLER, strings = setOf("marker"))
            val result = it.scanDex(group(rule)).getOrThrow()
            assertEquals(2, result.visited.logicalFiles)
            assertTrue(result.matchedGroups.isEmpty())
        }
    }

    @Test
    fun alternativesRetainPriorityAndDoNotReadPastAnEarlyHit() = runTest {
        val dex = annotatedDex()
        val start = Dex.open(dex).getOrThrow().use { it.body("invoke").code!!.offset.toInt() + 16 }
        val bad = dex.patch(start + 6, 65535, 2)
        val string = DexClassFilter(owner = CALLER, strings = setOf("marker"))
        val method = DexClassFilter(owner = CALLER, methods = setOf(target))
        fun alternatives(vararg filters: DexClassFilter) = DexScanQuery(mapOf("either" to filters.toList()))
        Dex.open(bad).getOrThrow().use { view ->
            val early = view.scan(alternatives(string, method)).getOrThrow()
            assertTrue(early.traversal.stopped)
            assertEquals(0, early.matches.getValue("either").alternative)
            val later = assertIs<ParseResult.Partial<DexScanResult>>(view.scan(alternatives(method, string)))
            assertEquals(1, later.value.matches.getValue("either").alternative)
            assertEquals(IssueKind.MALFORMED, later.issues.first().kind)
            val absent = method.copy(methods = setOf(target.copy(name = "missing")))
            assertIs<ParseResult.Partial<*>>(view.scan(group(absent)))
        }
    }

    @Test
    fun malformedUnusedOverloadFallsBackToActualReferences() = runTest {
        val dex = annotatedDex()
        val unused = Dex.open(dex).getOrThrow().use { view ->
            view.declaredMethods(setOf(CALLER)).getOrThrow().single {
                it.method.name == "used" && it.method.parameters == listOf("J")
            }
        }
        val methods = dex.binaryInput().read(92, 4).readU32Le().toInt()
        val malformed = dex.patch(methods + unused.index * 8 + 2, 65535, 2)
        Dex.open(malformed).getOrThrow().use {
            val result = it.scan(group(both)).getOrThrow()
            assertEquals("${PKG}Both;", result.matches.getValue("query").owner)
        }
    }

    @Test
    fun callerIndexIsOptInBoundedAndEquivalentToDirectTraversal() = runTest {
        val query = DexScanQuery(mapOf(
            "either" to listOf(both.copy(strings = setOf("marker", "split-marker"))),
            "typed" to listOf(both.copy(owner = CALLER, strings = setOf("marker"))),
            "miss" to listOf(DexClassFilter(methods = setOf(target.copy(parameters = listOf("J"))))),
        ))
        Dex.open(annotatedDex()).getOrThrow().use { view ->
            val expected = view.scan(query).getOrThrow()
            assertFalse(expected.usedCallerIndex)
            assertEquals(IssueKind.BUDGET, assertIs<ParseResult.Failure>(view.prepareCallerIndex(20)).issue.kind)
            assertFalse(view.scan(query).getOrThrow().usedCallerIndex)
            val stats = view.prepareCallerIndex(65536).getOrThrow()
            assertTrue(stats.bytes <= 65536)
            assertEquals(disassembledReferences.size, stats.references)
            assertEquals(stats, view.prepareCallerIndex(65536).getOrThrow())
            val indexed = view.scan(query).getOrThrow()
            assertTrue(indexed.usedCallerIndex)
            assertEquals(0, indexed.traversal.instructions)
            assertEquals(expected.matches, indexed.matches)
            view.dropCallerIndex()
            assertFalse(view.scan(query).getOrThrow().usedCallerIndex)
        }
    }

    @Test
    fun failedIndexDoesNotPublishPartialPostings() = runTest {
        val dex = annotatedDex()
        val start = Dex.open(dex).getOrThrow().use { it.body("invoke").code!!.offset.toInt() + 16 }
        Dex.open(dex.patch(start + 6, 65535, 2)).getOrThrow().use {
            assertIs<ParseResult.Failure>(it.prepareCallerIndex(65536))
            val result = it.scan(group(DexClassFilter(strings = setOf("marker")))).getOrThrow()
            assertFalse(result.usedCallerIndex)
            assertEquals(CALLER, result.matches.getValue("query").owner)
        }
    }

    @Test
    fun preservesPriorHitsOnBadEntriesAndScopesViewsToTheCallback() = runTest {
        val f = ZipFixture(
            member("classes.dex", annotatedDex()), member("classes2.dex", byteArrayOf(4, 5)),
            member("feature/classes3.dex", dexFixture()),
        )
        Apk.open(f.bytes).use { apk ->
            val early = apk.scanDex(group(both)).getOrThrow()
            assertEquals(1, early.visited.entries)
            assertTrue(early.visited.stopped)
            val query = group(both).copy(annotations = version)
            val partial = assertIs<ParseResult.Partial<DexArchiveResult>>(apk.scanDex(query, DexEntryScope.INCLUDING_NESTED))
            assertTrue("query" in partial.value.matchedGroups)
            assertEquals(listOf("classes.dex", "feature/classes3.dex"), partial.value.files.map { it.file.path })
            assertEquals(IssueKind.MALFORMED, partial.issues.first().kind)
            var borrowed: DexView? = null
            apk.visitDexFiles { _, view -> borrowed = view; DexFileVisit.STOP }.getOrThrow()
            assertFailsWith<IllegalStateException> { borrowed!!.stringAt(0) }
            assertFailsWith<CancellationException> {
                apk.visitDexFiles { _, _ -> throw CancellationException("cancel") }
            }
            val cancelled = async {
                apk.visitDexFiles { _, _ ->
                    currentCoroutineContext().cancel()
                    DexFileVisit.STOP
                }
            }
            assertFailsWith<CancellationException> { cancelled.await() }
        }
    }

    @Test
    fun methodOnlyAndClassOnlyHitsRetainSplitOwnership() = runTest {
        val xml = io.github.libchecker.kapk.binary.fixtureEntry("AndroidManifest.xml", canadaApk())
        val f = ZipFixture(member("AndroidManifest.xml", xml), member("classes.dex", annotatedDex()))
        Apk.open(baseApk()).use { base ->
            Apk.open(f.bytes).use { split ->
                val set = ApkSet.borrow(base, listOf(split)).getOrThrow()
                val result = set.scanDex(group(DexClassFilter(owner = CALLER))).getOrThrow()
                assertEquals("config.fr_rCA", result.files.single().file.splitName)
                assertNull(result.files.single().result.matches.getValue("query").methodUse)
                assertEquals(0, result.files.single().result.traversal.instructions)
            }
        }
    }

    @Test
    fun damagedStringProjectionPreservesIndependentCodeEvidence() = runTest {
        val bytes = annotatedDex()
        val index = Dex.open(bytes).getOrThrow().use {
            it.findString("~~R8{\"version\":\"9.1.0\"}").getOrThrow()!!
        }
        val input = bytes.binaryInput()
        val table = input.read(60, 4).readU32Le()
        val offset = input.read(table + index * 4L, 4).readU32Le().toInt()
        val bad = bytes.patch(offset, -1)
        Dex.open(bad).getOrThrow().use {
            val result = it.scan(group(both).copy(stringPrefixes = setOf("~~R8")))
            val partial = assertIs<ParseResult.Partial<DexScanResult>>(result)
            assertEquals("${PKG}Both;", partial.value.matches.getValue("query").owner)
            assertEquals(IssueKind.MALFORMED, partial.issues.single().kind)
        }
    }

    @Test
    fun duplicateEntryCannotBeHiddenByEarlyTermination() = runTest {
        val entry = member("classes.dex", annotatedDex())
        Apk.open(ZipFixture(entry, entry).bytes).use { apk ->
            val result = assertIs<ParseResult.Partial<DexArchiveResult>>(apk.scanDex(group(both)))
            assertEquals(IssueKind.AMBIGUOUS, result.issues.single().kind)
            assertTrue(result.value.files.isEmpty())
            assertIs<ParseResult.Failure>(apk.visitDexClasses { _, _, _ -> error("ambiguous") })
        }
    }

    @Test
    fun comparesCandidateAndIndexedHitsWithNaiveTypedEvidence() = runTest {
        Dex.open(annotatedDex()).getOrThrow().use { view ->
            val uses = mutableMapOf<String, MutableList<DexOperand>>()
            view.visitInstructions { instruction ->
                instruction.operand?.let { uses.getOrPut(instruction.caller.method.owner) { mutableListOf() }.add(it) }
                DexVisit.CONTINUE
            }.getOrThrow()
            val filters = mutableListOf<DexClassFilter>()
            for ((owner, refs) in uses) {
                val strings = refs.filterIsInstance<DexOperand.StringRef>().map { it.value }.toSet()
                val methods = refs.filterIsInstance<DexOperand.MethodRef>().map {
                    DexMethodPattern(it.method.owner, it.method.name, it.method.parameters)
                }.toSet()
                if (strings.isEmpty() && methods.isEmpty()) continue
                filters += DexClassFilter(owner, strings = strings, methods = methods)
                filters += DexClassFilter(owner, strings = setOf("absent", "marker"), methods = setOf(target))
                filters += DexClassFilter(owner, methods = setOf(target.copy(parameters = listOf("J"))))
            }
            val query = DexScanQuery(filters.indices.associate { it.toString() to listOf(filters[it]) })
            val expected = filters.indices.filter { index ->
                val filter = filters[index]
                val refs = uses.getValue(filter.owner!!)
                val strings = refs.filterIsInstance<DexOperand.StringRef>()
                val methods = refs.filterIsInstance<DexOperand.MethodRef>()
                (filter.strings.isEmpty() || strings.any { it.value in filter.strings }) &&
                    (filter.methods.isEmpty() || methods.any {
                        DexMethodPattern(it.method.owner, it.method.name, it.method.parameters) in filter.methods
                    })
            }.map { it.toString() }.toSet()
            val direct = view.scan(query).getOrThrow()
            assertEquals(expected, direct.matches.keys)
            val tableBytes = (view.header.strings + view.header.methods) * 4L
            assertIs<ParseResult.Failure>(view.prepareCallerIndex(tableBytes + 20))
            assertFalse(view.scan(query).getOrThrow().usedCallerIndex)
            view.prepareCallerIndex(65536).getOrThrow()
            val indexed = view.scan(query).getOrThrow()
            assertTrue(indexed.usedCallerIndex)
            assertEquals(direct.matches, indexed.matches)
        }
    }
}
