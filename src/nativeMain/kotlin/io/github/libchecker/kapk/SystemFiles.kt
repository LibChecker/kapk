package io.github.libchecker.kapk

import okio.FileSystem

internal actual val systemFiles: FileSystem get() = FileSystem.SYSTEM
