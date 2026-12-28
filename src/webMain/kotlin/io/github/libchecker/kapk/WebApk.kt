package io.github.libchecker.kapk

import io.github.libchecker.kapk.io.BlobArchiveSource
import org.w3c.files.Blob

suspend fun Apk.open(blob: Blob, options: ApkOptions = defaultOptions): ApkArchive =
    openOwned(BlobArchiveSource(blob), options)

suspend fun Apk.tryOpen(blob: Blob, options: ApkOptions = defaultOptions): ParseResult<ApkArchive> =
    parse { open(blob, options) }

suspend fun Apk.inspect(blob: Blob, options: ApkOptions = defaultOptions) = manifest(blob, options = options)

suspend fun Apk.manifest(
    blob: Blob,
    query: ManifestQuery = ManifestQuery.Basic,
    options: ApkOptions = defaultOptions,
) = tryOpen(blob, options.copy(selective = true)).readOnce(query)

suspend fun Apk.identity(blob: Blob, options: ApkOptions = defaultOptions) =
    manifest(blob, ManifestQuery.Identity, options).map { it.identity }

suspend fun <T> Apk.withSet(
    blob: Blob,
    device: DeviceSpec? = null,
    options: ApkOptions = defaultOptions,
    block: suspend (ApkSet) -> ParseResult<T>,
): ParseResult<T> = tryOpen(blob, options).useSet(device, block)

suspend fun Apk.overview(
    blob: Blob,
    locale: String? = null,
    options: ApkOptions = defaultOptions,
): ParseResult<ApkOverview> = tryOpen(blob, options).overviewOnce(locale)
