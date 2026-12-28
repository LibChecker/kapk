package io.github.libchecker.kapk

import io.github.libchecker.kapk.zip.AmbiguousEntry
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** A Basic manifest and file-level evidence. No open readers or DEX bodies escape the query. */
data class ApkOverview(
    val manifest: ApkManifest,
    val entryCount: Int,
    val dexFiles: List<DexFile>,
    val nativeLibraries: List<NativeLibrary>,
    val signingInfo: SigningInfo?,
    val locales: Set<String>,
    val applicationLabel: String?,
) {
    val identity get() = manifest.identity
}

private val overviewPrefixes = listOf(
    "AndroidManifest.xml".encodeToByteArray(), "resources.arsc".encodeToByteArray(),
) + rootDexPrefixes + libraryPrefixes + signaturePrefixes

private suspend fun List<ApkEntry>.unique(name: String): ApkEntry? {
    val context = currentCoroutineContext()
    var match: ApkEntry? = null
    for (entry in this) {
        context.ensureActive()
        if (entry.name != name) continue
        if (match != null) throw AmbiguousEntry(name)
        match = entry
    }
    return match
}

private fun <T> ParseResult<T>.evidence(issues: MutableList<ParseIssue>): T? {
    issues.addAll(this.issues)
    return valueOrNull()
}

/** Reuses an existing index, or scans once without retaining an index of unrelated names. */
@Throws(Exception::class)
suspend fun ApkArchive.overview(locale: String? = null): ParseResult<ApkOverview> {
    checkOpen()
    val candidates = try {
        zip.candidates(overviewPrefixes)
    } catch (e: Exception) {
        return ParseResult.Failure(e.asIssue())
    }
    val manifest = parse {
        candidates.unique("AndroidManifest.xml")
            ?: throw ApkException(ParseIssue(IssueKind.MISSING, "Missing entry: AndroidManifest.xml"))
    }.flatMap { readManifest(ManifestQuery.Basic, it) }
    return manifest.flatMap { basic ->
        parse { issues ->
            val dex = dexFiles(candidates).evidence(issues).orEmpty()
            val libraries = nativeLibraries(candidates).evidence(issues).orEmpty()
            val signing = signingInfo(candidates).evidence(issues)
            val table = parse { candidates.unique("resources.arsc") }
            val entry = table.evidence(issues)
            val locales = entry?.let { resources.locales(it).evidence(issues) }
            val label = basic.application?.label
            val needsTable = label?.reference?.let { it != 0 } == true
            val text = when {
                !needsTable || locales != null -> resources.resolveString(label, locale).evidence(issues)
                entry == null && table.isComplete -> {
                    issues += ParseIssue(IssueKind.MISSING, "Missing entry: resources.arsc")
                    null
                }
                else -> null
            }
            ApkOverview(basic, zip.directory.count.toInt(), dex, libraries, signing, locales.orEmpty(), text)
        }
    }
}

internal suspend fun ParseResult<ApkArchive>.overviewOnce(locale: String?): ParseResult<ApkOverview> =
    flatMap { archive -> archive.use { it.overview(locale) } }

suspend fun Apk.overview(
    bytes: ByteArray,
    locale: String? = null,
    options: ApkOptions = defaultOptions,
): ParseResult<ApkOverview> = tryOpen(bytes, options).overviewOnce(locale)

suspend fun Apk.overview(
    input: RandomAccessSource,
    locale: String? = null,
    options: ApkOptions = defaultOptions,
): ParseResult<ApkOverview> = tryBorrow(input, options).overviewOnce(locale)
