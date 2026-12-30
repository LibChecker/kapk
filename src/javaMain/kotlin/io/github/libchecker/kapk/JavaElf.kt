package io.github.libchecker.kapk

import java.io.File

suspend fun <T> Elf.withDetails(
    file: File, options: ApkOptions = Apk.defaultOptions, block: suspend (ElfDetails) -> ParseResult<T>,
) = withDetails(file.path, options, block)

suspend fun Elf.layout(file: File, options: ApkOptions = Apk.defaultOptions) = layout(file.path, options)
suspend fun Elf.recoverLayout(file: File, options: ApkOptions = Apk.defaultOptions) = recoverLayout(file.path, options)
suspend fun Elf.needed(file: File, options: ApkOptions = Apk.defaultOptions) = needed(file.path, options)

@Throws(Exception::class)
suspend fun Elf.visitSymbols(
    file: File, options: ApkOptions = Apk.defaultOptions, limits: ElfSymbolLimits = ElfSymbolLimits(),
    visitor: ElfSymbolVisitor,
) = visitSymbols(file.path, options, limits, visitor)

suspend fun ApkArchive.stageElf(entry: ApkEntry, file: File) = stageElf(entry, file.path)
