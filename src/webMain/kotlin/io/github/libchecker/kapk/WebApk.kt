package io.github.libchecker.kapk

import io.github.libchecker.kapk.io.BlobArchiveSource
import org.w3c.files.Blob

suspend fun Apk.open(blob: Blob, options: ApkOptions = ApkOptions()): ApkArchive =
    openOwned(BlobArchiveSource(blob), options)
