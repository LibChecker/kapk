package dev.kapk.sample

import io.github.libchecker.kapk.*

data class AppSummary(val packageName: String, val label: String?, val permissions: List<String>)

suspend fun overview(bytes: ByteArray, locale: String): ParseResult<ApkOverview> =
    Apk.overview(bytes, locale)

suspend fun summary(bytes: ByteArray, locale: String): ParseResult<AppSummary> =
    Apk.tryOpen(bytes).flatMap { archive ->
        archive.use { apk ->
            val query = ManifestQuery.Basic + ManifestField.PERMISSIONS
            apk.readManifest(query).flatMap { manifest ->
                apk.applicationLabel(locale).map { label ->
                    AppSummary(manifest.identity.packageName, label, manifest.permissions.orEmpty().map { it.name })
                }
            }
        }
    }

suspend fun streamDex(apk: ApkArchive, consume: suspend (ByteArray) -> Unit): Long? {
    val entry = apk.entry("classes.dex").getOrThrow() ?: return null
    val offset = apk.dataOffset(entry).getOrThrow()
    apk.readEntryTo(entry, consume).getOrThrow()
    return offset
}

suspend fun evidence(apk: ApkArchive): ParseResult<DexArchiveResult> = apk.scanDex {
    group("loader") {
        classPrefix("dev.kapk.fixture.")
        string("marker")
        calls("dev.kapk.fixture.Calls", "used", "java.lang.String")
    }
    annotations("kotlin.Metadata") { elements("mv") }
    stringPrefix("~~R8")
}

suspend fun callers(dex: DexView): Set<Int> {
    val pattern = DexMethodPattern("dev.kapk.fixture.Calls", "used", listOf("java.lang.String"))
    val targets = dex.findMethods(pattern).getOrThrow().toSet()
    val refs = DexCodeQuery(references = setOf(DexReferenceKind.METHOD))
    val callers = mutableSetOf<Int>()
    dex.visitReferenceIds(refs) { _, caller, _, _, _, target, _ ->
        if (target in targets) callers.add(caller)
        DexVisit.CONTINUE
    }.getOrThrow()
    check(callers == dex.findCallers(pattern).getOrThrow().map { it.callerMethodIndex }.toSet())
    return callers
}

suspend fun libraries(bytes: ByteArray): ParseResult<List<NativeLibrary>> {
    val device = DeviceSpec(35, listOf("arm64-v8a"), 420, listOf("fr-CA"))
    return Apk.withSet(bytes, device) { set -> set.nativeLibraries() }
}

/** Read the selected records without another lookup by name. */
suspend fun libraryLayouts(apk: ApkArchive, abi: String): List<ElfLayout> {
    val entries = apk.nativeLibraryEntries(abi = abi, strictNames = true).getOrThrow()
    return entries.map { apk.elfLayout(it).getOrThrow() }
}

suspend fun firstByte(apk: ApkArchive, entry: ApkEntry): Int? = apk.withEntryReader(entry) { reader ->
    val byte = ByteArray(1)
    if (reader.read(byte) == -1) null else byte[0].toInt() and 255
}
