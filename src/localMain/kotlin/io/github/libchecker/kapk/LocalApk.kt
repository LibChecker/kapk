package io.github.libchecker.kapk

import io.github.libchecker.kapk.io.FileArchiveSource
import okio.FileSystem
import okio.Path.Companion.toPath

internal expect val systemFiles: FileSystem

/** File operations run on the caller's thread. */
@Throws(Exception::class)
suspend fun Apk.open(path: String, options: ApkOptions = defaultOptions): ApkArchive {
    val source = try {
        FileArchiveSource(systemFiles, path.toPath())
    } catch (e: Exception) {
        throw ApkException(e.asIssue(), e)
    }
    return openOwned(source, options)
}

suspend fun Apk.tryOpen(path: String, options: ApkOptions = defaultOptions): ParseResult<ApkArchive> =
    parse { open(path, options) }

suspend fun Apk.inspect(path: String, options: ApkOptions = defaultOptions) = manifest(path, options = options)

suspend fun Apk.manifest(
    path: String,
    query: ManifestQuery = ManifestQuery.Basic,
    options: ApkOptions = defaultOptions,
) = tryOpen(path, options.copy(selective = true)).readOnce(query)

suspend fun Apk.identity(path: String, options: ApkOptions = defaultOptions) =
    manifest(path, ManifestQuery.Identity, options).map { it.identity }

suspend fun <T> Apk.withSet(
    path: String,
    device: DeviceSpec? = null,
    options: ApkOptions = defaultOptions,
    block: suspend (ApkSet) -> ParseResult<T>,
): ParseResult<T> = tryOpen(path, options).useSet(device, block)

suspend fun Apk.overview(
    path: String,
    locale: String? = null,
    options: ApkOptions = defaultOptions,
): ParseResult<ApkOverview> = tryOpen(path, options).overviewOnce(locale)
