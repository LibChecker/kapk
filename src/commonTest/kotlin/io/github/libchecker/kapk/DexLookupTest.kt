package io.github.libchecker.kapk

import io.github.libchecker.kapk.zip.ZipFixture
import io.github.libchecker.kapk.zip.patch
import kotlinx.coroutines.test.runTest
import kotlin.test.*

private const val CALLS_JAVA = "dev.kapk.fixture.Calls"
private const val CALLS_DEX = "Ldev/kapk/fixture/Calls;"
private const val POOL_ONLY = "~~R8{\"version\":\"8.9.0\"}"

class DexLookupTest {
    @Test fun descriptorsAcceptPrimitiveObjectAndArrayTypes() {
        assertEquals("Z", Dex.descriptor("boolean"))
        assertEquals("V", Dex.descriptor("void"))
        assertEquals("[[I", Dex.descriptor("int[][]"))
        assertEquals("[[I", Dex.descriptor("[[I"))
        assertEquals("[Ljava/lang/String;", Dex.descriptor("java.lang.String[]"))
        assertEquals(CALLS_DEX, Dex.descriptor(CALLS_JAVA))
        assertEquals(CALLS_DEX, Dex.descriptor(CALLS_DEX))
        for (type in listOf("", "[]", "void[]", "[V", "Lbad.name;", "Lbad//path;", "[int", "bad..class", "[".repeat(256) + "I")) {
            assertFailsWith<IllegalArgumentException>(type) { Dex.descriptor(type) }
        }
        assertFailsWith<IllegalArgumentException> { dexScanQuery { group("any") { calls(CALLS_JAVA, "x", "void") } } }
    }

    @Test fun invalidPlansFailBeforeReadingADex() = runTest {
        assertFailsWith<IllegalArgumentException> { DexScanQuery() }
        assertFailsWith<IllegalArgumentException> { dexScanQuery { group("empty") {} } }
        assertFailsWith<IllegalArgumentException> { dexScanQuery { group("x") { className("a"); classPrefix("b") } } }
        assertFailsWith<IllegalArgumentException> { dexScanQuery { annotations("a"); annotations("b") } }
        Apk.open(ZipFixture(member("classes.dex", annotatedDex(), true)).bytes).use { apk ->
            val before = apk.session.budget.outputLeft
            assertFailsWith<IllegalArgumentException> { apk.scanDex {} }
            assertEquals(before, apk.session.budget.outputLeft)
        }
    }

    @Test fun dslCompilesToOneScanWithIndependentGroupsAndOrderedAlternatives() = runTest {
        val dex = annotatedDex()
        val plan = dexScanQuery {
            group("loader") {
                classPrefix("dev.kapk.fixture.")
                string("split-marker")
                calls(CALLS_JAVA, "used", "java.lang.String")
            }
            group("choice") { className("missing.Class") }
            group("choice") { className(CALLS_DEX) }
            group("wildcard") { calls(CALLS_JAVA, "used") }
            group("empty") { callsNoArgs(CALLS_JAVA, "used") }
            group("unused") { calls(DexMethodPattern(CALLS_JAVA, "used", listOf("long"), "java.lang.String")) }
            annotations("kotlin.Metadata") { elements("mv"); owners("dev.kapk.fixture.MetadataSample") }
            poolString("marker")
            stringPrefix("~~R8")
            maxPrefixMatchChars = 48
        }
        assertEquals("Ldev/kapk/fixture/", plan.groups.getValue("loader").single().ownerPrefix)
        assertEquals(listOf("Ljava/lang/String;"), plan.groups.getValue("loader").single().methods.single().parameters)
        assertNull(plan.groups.getValue("wildcard").single().methods.single().parameters)
        assertEquals(emptyList(), plan.groups.getValue("empty").single().methods.single().parameters)
        Apk.open(ZipFixture(member("classes.dex", dex, true)).bytes, ApkOptions(outputBytes = dex.size.toLong())).use {
            val scan = it.scanDex(plan).getOrThrow().files.single().result
            assertEquals(setOf("loader", "choice", "wildcard"), scan.matches.keys)
            assertEquals("Ldev/kapk/fixture/Both;", scan.matches.getValue("loader").owner)
            assertEquals(1, scan.matches.getValue("choice").alternative)
            assertEquals(setOf("mv"), scan.annotations.single().elements.keys)
            assertEquals(3, scan.strings.size)
            assertEquals(0L, it.session.budget.outputLeft)
        }
    }

    @Test fun shortcutsDistinguishDefinitionsPoolAndActualInstructions() = runTest {
        val f = ZipFixture(member("classes.dex", annotatedDex()), member("feature/classes2.dex", annotatedDex(), true))
        Apk.open(f.bytes).use {
            assertTrue(it.hasClass(CALLS_JAVA).getOrThrow())
            assertTrue(it.hasClass(CALLS_DEX).getOrThrow())
            assertFalse(it.hasClass("java.lang.String").getOrThrow())
            assertTrue(it.hasClassPrefix("dev.kapk.fixture.").getOrThrow())
            assertFalse(it.hasClassPrefix("missing.").getOrThrow())
            assertTrue(it.hasString(POOL_ONLY).getOrThrow())
            assertFalse(it.usesString(POOL_ONLY).getOrThrow())
            assertTrue(it.usesString("marker").getOrThrow())
            val files = it.findClasses("Ldev/kapk/fixture/Calls", DexEntryScope.INCLUDING_NESTED).getOrThrow()
            assertEquals(listOf("classes.dex", "feature/classes2.dex"), files.map { hit -> hit.file.path })
            assertTrue(files.all { hit -> hit.descriptor == CALLS_DEX })
            val partial = it.findClasses("dev.", maxMatches = 1)
            assertTrue(partial.isPartial)
            assertEquals(1, partial.valueOrNull()?.size)
        }
        Apk.open(ZipFixture(member("classes.dex", annotatedDex(), true)).bytes, ApkOptions(maxBufferBytes = 0)).use {
            assertTrue(it.hasClass(CALLS_JAVA).getOrThrow())
            assertTrue(it.findClasses("dev.").getOrThrow().isNotEmpty())
        }
    }

    @Test fun missingEvidenceAfterDamageDoesNotBecomeACompleteNegative() = runTest {
        val f = ZipFixture(member("classes.dex", byteArrayOf()), member("classes2.dex", annotatedDex()))
        Apk.open(f.bytes).use {
            val positive = it.hasClass(CALLS_JAVA)
            assertTrue(positive.isPartial)
            assertEquals(true, positive.valueOrNull())
            val missing = it.hasString("missing")
            assertTrue(missing.isPartial)
            assertNull(missing.getOrNull())
            assertEquals(false, missing.valueOrNull())
        }
    }

    @Test fun tableIdsAndDirectAndIndexedCallSitesAgreeWithDisassembly() = runTest {
        val target = DexMethodPattern(CALLS_JAVA, "used", listOf("java.lang.String"), "java.lang.String")
        Dex.openOrThrow(annotatedDex()).use { dex ->
            assertEquals(dex.findType(CALLS_DEX), dex.findType(CALLS_JAVA))
            assertNotNull(dex.findType("java.lang.String").getOrThrow())
            assertNotNull(dex.findType("int[]").getOrThrow())
            assertNull(dex.findType("missing.Class").getOrThrow())
            assertEquals(2, dex.findMethods(DexMethodPattern(CALLS_JAVA, "used")).getOrThrow().size)
            assertEquals(listOf(15), dex.findMethods(target).getOrThrow())
            assertEquals(CALLS_DEX, dex.methodAt(15).getOrThrow().owner)
            assertTrue(dex.findMethods(target.copy(parameters = emptyList())).getOrThrow().isEmpty())
            assertTrue(dex.findCallers(target.copy(parameters = listOf("long"))).getOrThrow().isEmpty())
            val direct = dex.findCallers(target).getOrThrow()
            assertEquals(listOf(0, 0, 2), direct.map { it.codeUnitOffset })
            assertTrue(direct.all { it.targetMethodIndex == 15 })
            for (call in direct) {
                assertEquals(dex.classDescriptorAt(call.classIndex).getOrThrow(), dex.methodAt(call.callerMethodIndex).getOrThrow().owner)
            }
            val limited = dex.findCallers(target, maxMatches = 2)
            assertTrue(limited.isPartial)
            assertEquals(direct.take(2), limited.valueOrNull())
            dex.prepareCallerIndex(65536).getOrThrow()
            assertEquals(direct, dex.findCallers(target).getOrThrow())
            assertEquals(limited, dex.findCallers(target, maxMatches = 2))
            val scan = dex.scan { group("used") { calls(target) } }.getOrThrow()
            assertTrue(scan.usedCallerIndex)
        }
    }

    @Test fun invalidInvokesKeepEarlierCallSitesPartial() = runTest {
        val bytes = annotatedDex()
        val offset = Dex.openOrThrow(bytes).use { it.body("invoke").code!!.offset.toInt() + 16 }
        Dex.openOrThrow(bytes.patch(offset + 6, 65535, 2)).use {
            val result = it.findCallers(DexMethodPattern(CALLS_DEX, "used"))
            assertTrue(result.isPartial)
            assertEquals(IssueKind.MALFORMED, result.issues.single().kind)
            assertEquals(2, result.valueOrNull()?.size)
        }
    }
}
