package io.github.libchecker.kapk

import java.io.File

@Throws(Exception::class)
suspend fun Apk.open(file: File, options: ApkOptions = defaultOptions): ApkArchive = open(file.path, options)

suspend fun Apk.tryOpen(file: File, options: ApkOptions = defaultOptions): ParseResult<ApkArchive> =
    parse { open(file, options) }

suspend fun Apk.inspect(file: File, options: ApkOptions = defaultOptions) = manifest(file, options = options)

suspend fun Apk.manifest(
    file: File,
    query: ManifestQuery = ManifestQuery.Basic,
    options: ApkOptions = defaultOptions,
) = tryOpen(file, options.copy(selective = true)).readOnce(query)

suspend fun Apk.identity(file: File, options: ApkOptions = defaultOptions) =
    manifest(file, ManifestQuery.Identity, options).map { it.identity }

suspend fun <T> Apk.withSet(
    file: File,
    device: DeviceSpec? = null,
    options: ApkOptions = defaultOptions,
    block: suspend (ApkSet) -> ParseResult<T>,
): ParseResult<T> = tryOpen(file, options).useSet(device, block)

suspend fun Apk.overview(
    file: File,
    locale: String? = null,
    options: ApkOptions = defaultOptions,
): ParseResult<ApkOverview> = tryOpen(file, options).overviewOnce(locale)
