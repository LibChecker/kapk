package dev.kapk.sample

import io.github.libchecker.kapk.*

suspend fun packageName(path: String): ParseResult<String> = Apk.identity(path).map { it.packageName }
