package io.github.libchecker.kapk

private val applicationFields = ManifestQuery.of(ManifestField.APPLICATION)

suspend fun ApkArchive.applicationLabel(locale: String? = null, fallback: Boolean = true): ParseResult<String?> =
    readManifest(applicationFields).flatMap { resources.resolveString(it.application?.label, locale, fallback) }

suspend fun ApkSet.applicationLabel(locale: String? = null, fallback: Boolean = true): ParseResult<String?> =
    base.archive.readManifest(applicationFields).flatMap {
        resources.resolveString(it.application?.label, locale, fallback)
    }

/** Resolve an unqualified icon and confirm its ZIP entry. No device-specific selection or rendering. */
suspend fun ApkArchive.applicationIconPath(): ParseResult<String?> =
    iconPath(resources) { this }

suspend fun ApkSet.applicationIconPath(): ParseResult<String?> =
    base.archive.iconPath(resources) { split -> members.first { it.identity.splitName == split }.archive }

private suspend fun ApkArchive.iconPath(
    resolver: ResourceResolver,
    archive: (String?) -> ApkArchive,
): ParseResult<String?> = readManifest(applicationFields).flatMap { manifest ->
    val icon = manifest.application?.icon
    suspend fun checked(path: String?, split: String?): ParseResult<String?> {
        if (path == null) return ParseResult.Partial(null, listOf(ParseIssue(IssueKind.MISSING, "No unqualified icon path")))
        return archive(split).entry(path).flatMap { entry ->
            if (entry == null || entry.isDirectory) {
                ParseResult.Partial(null, listOf(ParseIssue(IssueKind.MISSING, "Missing icon entry: $path")))
            } else ParseResult.Complete(path)
        }
    }
    when {
        icon == null || icon.type == 0 || icon.reference == 0 -> ParseResult.Complete(null)
        icon.reference != null -> resolver.resolve(icon.data).flatMap { checked(it?.value?.text, it?.splitName) }
        else -> resolver.resolveString(icon).flatMap { checked(it, null) }
    }
}
