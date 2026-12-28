package dev.kapk.sample

import io.github.libchecker.kapk.*
import org.w3c.files.Blob

suspend fun packageName(file: Blob): ParseResult<String> = Apk.identity(file).map { it.packageName }
