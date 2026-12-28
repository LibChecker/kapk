package io.github.libchecker.kapk

import io.github.libchecker.kapk.zip.Member
import io.github.libchecker.kapk.zip.ZipFixture
import io.github.libchecker.kapk.zip.patch
import io.github.libchecker.kapk.zip.u32
import io.github.libchecker.kapk.zip.u64
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StructureTest {
    @Test
    fun mapsOnlyDirectAbiChildrenAndReportsAlignmentForStoredLibraries() = runTest {
        val path = "lib/arm64-v8a/libfixture.so"
        val padding = ByteArray(16384 - (35 + 1) - (35 + path.length))
        val f = ZipFixture(
            Member("x".encodeToByteArray(), payload = padding),
            Member(path.encodeToByteArray()),
            Member("lib/x86/libother.so".encodeToByteArray(), method = 8),
            Member("lib/armeabi/libthird.so".encodeToByteArray(), flags = 8),
            Member("assets/lib/libnoise.so".encodeToByteArray()),
            Member("lib/x86/nested/libnoise.so".encodeToByteArray()),
            Member("lib/../libnoise.so".encodeToByteArray()),
        )
        Apk.open(f.bytes).use {
            val libs = it.nativeLibraries().getOrThrow()
            assertEquals(listOf("arm64-v8a", "x86", "armeabi"), libs.map { lib -> lib.abi })
            assertEquals(16384L, libs.first().dataOffset)
            assertEquals(true, libs.first().zipAligned16KiB)
            assertNull(libs[1].zipAligned16KiB)
            assertEquals(false, libs[2].zipAligned16KiB)
        }
    }

    private fun block(pairLength: Long = 4): Pair<ByteArray, Long> {
        val f = ZipFixture(Member("META-INF/CERT.RSA".encodeToByteArray()))
        val ids = listOf(0x7109871aL, 0xf05368c0L, 0x1b93ad61L, 0x70e1c89fL, 123L)
        var pairs = byteArrayOf()
        for (id in ids) pairs += u64(pairLength) + u32(id)
        val length = u64(24L + pairs.size)
        val block = length + pairs + length + "APK Sig Block 42".encodeToByteArray()
        val bytes = f.bytes.patch(f.end + 16, f.central.toLong() + block.size)
        return (bytes.copyOfRange(0, f.central) + block + bytes.copyOfRange(f.central, bytes.size)) to f.central.toLong()
    }

    @Test
    fun reportsAllPairIdsWithoutClaimingAuthenticity() = runTest {
        val (bytes, start) = block()
        Apk.open(bytes).use {
            val info = it.signingInfo().getOrThrow()
            assertEquals(SignatureScheme.entries.toSet(), info.detectedSchemes)
            assertEquals(start, info.blockOffset)
            assertEquals(123, info.blockIds.last())
            assertEquals(VerificationStatus.NOT_VERIFIED, info.verification)
        }
        Apk.open(baseApk()).use {
            assertTrue(it.signingInfo().getOrThrow().detectedSchemes.isEmpty())
        }
    }

    @Test
    fun malformedBlockPreservesIndependentJarEvidence() = runTest {
        val (bytes, start) = block()
        for (bad in listOf(block(0).first, block(Long.MAX_VALUE).first, bytes.patch(start.toInt(), 1))) {
            Apk.open(bad).use {
                val result = assertIs<ParseResult.Partial<SigningInfo>>(it.signingInfo())
                assertEquals(setOf(SignatureScheme.V1), result.value.detectedSchemes)
                assertEquals(IssueKind.MALFORMED, result.issues.single().kind)
            }
        }
    }
}
