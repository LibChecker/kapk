package io.github.libchecker.kapk

import io.github.libchecker.kapk.io.FileArchiveSource
import okio.FileSystem
import okio.Path.Companion.toPath

internal expect val systemFiles: FileSystem

/** File operations run on the caller's thread. */
@Throws(Exception::class)
suspend fun Apk.open(path: String, options: ApkOptions = ApkOptions()): ApkArchive {
    val source = try {
        FileArchiveSource(systemFiles, path.toPath())
    } catch (e: Exception) {
        throw ApkException(e.asIssue(), e)
    }
    return openOwned(source, options)
}
