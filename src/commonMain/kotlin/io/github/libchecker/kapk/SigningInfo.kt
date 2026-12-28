package io.github.libchecker.kapk

import io.github.libchecker.kapk.io.BudgetExceeded
import io.github.libchecker.kapk.io.Limit
import io.github.libchecker.kapk.zip.field
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

enum class SignatureScheme { V1, V2, V3, V31, V32 }
enum class VerificationStatus { NOT_VERIFIED }

/** Structural evidence only. IDs can occur even in a tampered or unsigned file. */
data class SigningInfo(
    val detectedSchemes: Set<SignatureScheme>,
    val blockIds: List<Int>,
    val blockOffset: Long?,
) {
    val verification get() = VerificationStatus.NOT_VERIFIED
}

internal val signaturePrefixes = listOf("META-INF/".encodeToByteArray())

private val schemeIds = mapOf(
    0x7109871a to SignatureScheme.V2,
    0xf05368c0.toInt() to SignatureScheme.V3,
    0x1b93ad61 to SignatureScheme.V31,
    0x70e1c89f to SignatureScheme.V32,
)

private val magic = "APK Sig Block 42".encodeToByteArray()

/** Reads pair headers immediately before the central directory, skipping signer payloads. */
@Throws(Exception::class)
suspend fun ApkArchive.signingInfo(): ParseResult<SigningInfo> = signingInfo(null)

internal suspend fun ApkArchive.signingInfo(candidates: List<ApkEntry>?): ParseResult<SigningInfo> = parse { issues ->
    val schemes = mutableSetOf<SignatureScheme>()
    val ids = mutableListOf<Int>()
    var blockOffset: Long? = null
    val signatures = matchingEntries(candidates, signaturePrefixes) { entry ->
        val path = entry.name
        path != null && path.startsWith("META-INF/") && path.indexOf('/', 9) < 0 &&
            (path.endsWith(".RSA", true) || path.endsWith(".DSA", true) || path.endsWith(".EC", true))
    }
    if (signatures.isNotEmpty()) schemes += SignatureScheme.V1
    val end = zip.directory.offset
    if (end >= 24) {
        val input = session.root
        val footer = input.field(end - 24, 24)
        footer.skip(8)
        if (footer.readBytes(16).contentEquals(magic)) {
            try {
                footer.seek(0)
                val size = footer.readOffsetLe()
                require(size in 24..(end - 8)) { "Invalid signing block length" }
                if (size + 8 > 32L * 1024 * 1024) throw BudgetExceeded(Limit.WINDOW)
                val start = end - 8 - size
                require(input.field(start, 8).readOffsetLe() == size) { "Mismatched signing block lengths" }
                blockOffset = start
                var at = start + 8
                val stop = end - 24
                while (at < stop) {
                    currentCoroutineContext().ensureActive()
                    if (ids.size >= 4096) throw BudgetExceeded(Limit.ENTRIES)
                    require(stop - at >= 12) { "Truncated signing pair" }
                    val pair = input.field(at, 12)
                    val length = pair.readOffsetLe()
                    require(length in 4..(stop - at - 8)) { "Invalid signing pair length" }
                    val id = pair.readU32Le().toInt()
                    ids += id
                    schemeIds[id]?.let { schemes += it }
                    at += 8 + length
                }
            } catch (e: Exception) {
                issues += e.asIssue()
            }
        }
    }
    SigningInfo(schemes, ids, blockOffset)
}
