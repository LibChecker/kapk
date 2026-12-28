package io.github.libchecker.kapk

import io.github.libchecker.kapk.zip.Member
import io.github.libchecker.kapk.zip.ZipFixture
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

internal fun member(path: String, bytes: ByteArray, deflated: Boolean = false) =
    Member(path.encodeToByteArray(), method = if (deflated) 8 else 0, payload = bytes)

private fun number(n: Int): ByteArray =
    if (n < 128) byteArrayOf(n.toByte()) else byteArrayOf((128 or (n and 127)).toByte()) + number(n ushr 7)

private fun field(id: Int, data: ByteArray) = number(id * 8 + 2) + number(data.size) + data
private fun scalar(id: Int, value: Int) = number(id * 8) + number(value)
private fun text(id: Int, s: String) = field(id, s.encodeToByteArray())

private fun variant(number: Int, sdk: Int, path: String, targeted: Boolean): ByteArray {
    val target = field(1, field(1, field(1, scalar(1, sdk))))
    val metadata = field(1, text(1, "base") + scalar(6, 1))
    val master = field(2, text(2, path) + field(3, scalar(2, 1)))
    val config = if (targeted) {
        val language = field(1, field(3, text(1, "fr")))
        field(2, language + text(2, "canada.apk") + field(3, text(1, "config.fr_rCA")))
    } else byteArrayOf()
    return field(1, field(1, target) + field(2, metadata + master + config) + scalar(3, number))
}

class ContainerTest {
    private val xapk = """{"package_name":"dev.kapk.fixture","version_code":42,"split_apks":[
        {"file":"dev.kapk.fixture.apk","id":"base"},{"file":"language.apk","id":"config.fr_rCA"}]}"""

    @Test
    fun onlyOpensDeclaredXapkMembersAndReleasesChildren() = runTest {
        val f = ZipFixture(
            member("manifest.json", xapk.encodeToByteArray(), true),
            member("language.apk", canadaApk(), true),
            member("dev.kapk.fixture.apk", baseApk()),
            member("decoy.apk", byteArrayOf()),
        )
        Apk.open(f.bytes).use { outer ->
            val catalog = outer.container().getOrThrow()
            assertEquals(ContainerFormat.XAPK, catalog.format)
            val before = outer.session.budget.outputLeft
            val opened = catalog.openSet().getOrThrow()
            opened.use {
                assertEquals(2, it.set.members.size)
                assertEquals("Titre", it.set.resolve(0x7f020003, "fr-CA").getOrThrow()?.value?.text)
                assertTrue(before - outer.session.budget.outputLeft >= canadaApk().size)
            }
            assertFailsWith<IllegalStateException> { opened.set.base.archive.readManifest() }
            assertEquals(xapk, outer.readEntry("manifest.json").getOrThrow().decodeToString())
        }
    }

    @Test
    fun requiresOneVariantAndMatchesDeviceSdkAndLanguage() = runTest {
        val toc = text(4, "dev.kapk.fixture") + variant(0, 26, "first.apk", false) +
            variant(1, 32, "second.apk", true)
        val f = ZipFixture(
            member("toc.pb", toc), member("first.apk", baseApk()),
            member("second.apk", baseApk(), true), member("canada.apk", canadaApk()),
        )
        Apk.open(f.bytes).use { outer ->
            val container = outer.container().getOrThrow()
            assertEquals(listOf(0, 1), container.variants.map { it.number })
            assertEquals(IssueKind.AMBIGUOUS, assertIs<ParseResult.Failure>(container.openSet()).issue.kind)
            assertIs<ParseResult.Failure>(container.openSet(DeviceSpec(23)))
            assertIs<ParseResult.Failure>(container.openSet(variant = 0, paths = setOf("second.apk")))
            container.openSet(DeviceSpec(28)).getOrThrow().use {
                assertEquals(setOf("first.apk"), it.paths)
            }
            container.openSet(DeviceSpec(35, locales = listOf("fr-CA"))).getOrThrow().use {
                assertEquals(setOf("second.apk", "canada.apk"), it.paths)
            }
            container.openSet(DeviceSpec(35, locales = listOf("en"))).getOrThrow().use {
                assertEquals(setOf("second.apk"), it.paths)
            }
        }
    }

    @Test
    fun flatApksUsesStrictNamesAndSharedLimits() = runTest {
        val f = ZipFixture(
            member("base.apk", baseApk()), member("split_lang.apk", canadaApk()),
            member("assets/other.apk", byteArrayOf()),
        )
        Apk.open(f.bytes).use { outer ->
            outer.container().getOrThrow().openSet().getOrThrow().use {
                assertEquals(listOf(null, "config.fr_rCA"), it.set.members.map { it.identity.splitName })
            }
        }
        for (options in listOf(ApkOptions(maxArchiveDepth = 0), ApkOptions(maxNestedApks = 1))) {
            Apk.open(f.bytes, options).use { outer ->
                val failure = assertIs<ParseResult.Failure>(outer.container().getOrThrow().openSet())
                assertEquals(IssueKind.BUDGET, failure.issue.kind)
            }
        }
    }

    @Test
    fun rejectsInvalidPathsMalformedProtobufAndMissingMembers() = runTest {
        for (data in listOf(
            member("toc.pb", byteArrayOf(10, 100)),
            member("manifest.json", xapk.replace("language.apk", "../escape.apk").encodeToByteArray()),
            member("manifest.json", "{}".encodeToByteArray()),
        )) {
            Apk.open(ZipFixture(data).bytes).use { assertIs<ParseResult.Failure>(it.container()) }
        }
        Apk.open(ZipFixture(member("manifest.json", xapk.encodeToByteArray())).bytes).use {
            assertEquals(IssueKind.MISSING, assertIs<ParseResult.Failure>(it.container().getOrThrow().openSet()).issue.kind)
        }
    }

    @Test
    fun rejectsExcessiveJsonDepthAndCumulativeNestedBuffers() = runTest {
        val deep = "[".repeat(70) + "]".repeat(70)
        val json = ZipFixture(member("manifest.json", deep.encodeToByteArray()))
        Apk.open(json.bytes).use {
            assertEquals(IssueKind.BUDGET, assertIs<ParseResult.Failure>(it.container()).issue.kind)
        }
        val f = ZipFixture(member("base.apk", baseApk(), true), member("split_ca.apk", canadaApk(), true))
        Apk.open(f.bytes, ApkOptions(maxBufferBytes = 4100)).use {
            val result = it.container().getOrThrow().openSet()
            assertEquals(IssueKind.BUDGET, assertIs<ParseResult.Failure>(result).issue.kind)
        }
    }
}
