package io.github.libchecker.kapk

import io.github.libchecker.kapk.container.Descriptor
import io.github.libchecker.kapk.container.Targeting
import io.github.libchecker.kapk.container.Variant
import io.github.libchecker.kapk.container.bundleToc
import io.github.libchecker.kapk.io.BudgetExceeded
import io.github.libchecker.kapk.io.Limit
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull

enum class ContainerFormat { APKS, XAPK }

data class DeviceSpec(
    val sdk: Int,
    val abis: List<String> = emptyList(),
    val densityDpi: Int? = null,
    val locales: List<String> = emptyList(),
    val modules: Set<String> = emptySet(),
) {
    init {
        require(sdk >= 1 && (densityDpi == null || densityDpi in 1..65535))
    }
}

data class ApkVariant(val number: Int, val paths: List<String>)

/** Owns the selected nested archives. Keep the outer archive open while using this set. */
class OpenedApkSet internal constructor(val set: ApkSet, val paths: Set<String>) : AutoCloseable {
    override fun close() {
        for (member in set.members.asReversed()) member.archive.close()
    }
}

class ApkContainer internal constructor(
    private val archive: ApkArchive,
    val format: ContainerFormat,
    val packageName: String?,
    private val version: Long?,
    private val catalog: List<Variant>,
) {
    val variants = catalog.map { variant -> ApkVariant(variant.number, variant.members.map { it.path }) }

    /** Select one variant. Explicit paths must be declared in that same variant. */
    @Throws(Exception::class)
    suspend fun openSet(
        device: DeviceSpec? = null,
        variant: Int? = null,
        paths: Set<String>? = null,
    ): ParseResult<OpenedApkSet> = parse {
        archive.checkOpen()
        val candidates = catalog.filter { variant == null || variant == it.number }
        val chosen = when {
            device != null -> candidates.sortedByDescending { it.number }.firstOrNull { it.targeting.matches(device) }
            candidates.size == 1 -> candidates.single()
            candidates.isEmpty() -> null
            else -> throw ApkException(ParseIssue(IssueKind.AMBIGUOUS, "Specify one APK variant or a device"))
        } ?: throw ApkException(ParseIssue(IssueKind.MISSING, "No matching APK variant"))
        val selected = when {
            paths != null -> {
                require(device == null) { "Choose either paths or device targeting" }
                val matches = chosen.members.filter { it.path in paths }
                require(matches.size == paths.size) { "Undeclared APK member" }
                matches
            }
            device != null -> chosen.members.filter {
                (!it.onDemand || it.module in device.modules) && it.targeting.matches(device)
            }
            else -> {
                if (chosen.members.any { it.targeting != Targeting() || it.onDemand }) {
                    throw ApkException(ParseIssue(IssueKind.AMBIGUOUS, "Select APK paths or provide a device"))
                }
                chosen.members
            }
        }
        if (selected.size > archive.options.maxNestedApks) throw BudgetExceeded(Limit.ENTRIES)
        require(selected.count { it.base } == 1) { "Expected exactly one base or standalone APK" }
        val opened = mutableListOf<ApkArchive>()
        val configs = mutableSetOf<ApkArchive>()
        var remaining = archive.options.maxBufferBytes.toLong()
        try {
            for (descriptor in selected.sortedByDescending { it.base }) {
                currentCoroutineContext().ensureActive()
                val entry = archive.requireEntry(descriptor.path)
                if (entry.method != 0) {
                    if (entry.size > remaining) throw BudgetExceeded(Limit.WINDOW)
                    remaining -= entry.size
                }
                val child = archive.nested(entry)
                opened.add(child)
                val splitId = descriptor.splitId
                if (splitId != null && !descriptor.base) {
                    val actual = child.readManifest(ManifestQuery.Identity).getOrThrow().identity.splitName
                    require(actual == splitId) { "Split name mismatch for ${descriptor.path}" }
                    if (descriptor.bundleConfig) configs.add(child)
                }
            }
            val set = ApkSet.assemble(opened.first(), opened.drop(1), configs).getOrThrow()
            val identity = set.base.identity
            require(packageName == null || packageName == identity.packageName) { "Declared package mismatch" }
            require(version == null || version == identity.versionCode ||
                version == identity.versionCode?.and(0xffffffffL)) { "Declared version mismatch" }
            OpenedApkSet(set, selected.map { it.path }.toSet())
        } catch (failure: Throwable) {
            opened.asReversed().forEach { it.close() }
            throw failure
        }
    }
}

@Throws(Exception::class)
suspend fun ApkArchive.container(): ParseResult<ApkContainer> = parse {
    checkOpen()
    val index = zip.index()
    val toc = index.find("toc.pb")
    val json = index.find("manifest.json")
    val limit = minOf(4 * 1024 * 1024, options.maxBufferBytes)
    require(toc == null || json == null) { "Conflicting container metadata" }
    val result = when {
        toc != null -> {
            val (pkg, variants) = bundleToc(zip.readBytes(toc, limit))
            container(ContainerFormat.APKS, pkg, null, variants)
        }
        json != null -> {
            val bytes = zip.readBytes(json, limit)
            checkJsonLimits(bytes)
            val root = Json.parseToJsonElement(bytes.decodeToString(throwOnInvalidSequence = true))
            require(root is JsonObject)
            val pkg = requireNotNull(root.string("package_name"))
            val version = root["version_code"]?.let { requireNotNull((it as? JsonPrimitive)?.longOrNull) }
            val declarations = root["split_apks"]
            val members = if (declarations == null) {
                listOf(Descriptor("$pkg.apk", true))
            } else {
                require(declarations is JsonArray)
                declarations.map {
                    require(it is JsonObject)
                    val path = requireNotNull(it.string("file"))
                    val id = it.string("id")
                    Descriptor(path, id == "base" || path == "$pkg.apk" || path == "base.apk")
                }
            }
            container(ContainerFormat.XAPK, pkg, version, listOf(Variant(0, members)))
        }
        index.find("base.apk") != null -> {
            val members = index.entries.mapNotNull {
                val path = it.name ?: return@mapNotNull null
                if (path == "base.apk" || (path.startsWith("split_") && path.endsWith(".apk") && '/' !in path)) {
                    Descriptor(path, path == "base.apk")
                } else null
            }
            container(ContainerFormat.APKS, null, null, listOf(Variant(0, members)))
        }
        else -> throw UnsupportedOperationException("Unknown APK container")
    }
    currentCoroutineContext().ensureActive()
    result
}

// Cap nested structures and collection sizes before constructing the JSON tree.
private suspend fun checkJsonLimits(bytes: ByteArray) {
    val context = currentCoroutineContext()
    var depth = 0
    var separators = 0
    var quoted = false
    var escaped = false
    for (i in bytes.indices) {
        if (i % 8192 == 0) context.ensureActive()
        val c = bytes[i].toInt().toChar()
        if (escaped) {
            escaped = false
        } else if (quoted && c == '\\') {
            escaped = true
        } else if (c == '"') {
            quoted = !quoted
        } else if (!quoted) {
            when (c) {
                '[', '{' -> if (++depth > 64) throw BudgetExceeded(Limit.DEPTH)
                ']', '}' -> require(--depth >= 0)
                ',', ':' -> if (++separators > 100000) throw BudgetExceeded(Limit.NODES)
            }
        }
    }
    require(!quoted && depth == 0)
}

private fun JsonObject.string(key: String): String? {
    val field = get(key) ?: return null
    require(field is JsonPrimitive && field.isString && field.content.isNotBlank())
    return field.content
}

private fun ApkArchive.container(
    format: ContainerFormat,
    pkg: String?,
    version: Long?,
    variants: List<Variant>,
): ApkContainer {
    require(variants.isNotEmpty() && variants.distinctBy { it.number }.size == variants.size)
    for (variant in variants) {
        val paths = mutableSetOf<String>()
        for (member in variant.members) {
            val path = member.path
            require(path.endsWith(".apk") && '\\' !in path && '\u0000' !in path &&
                path.split('/').none { it == "." || it == ".." || it.isEmpty() }) { "Invalid APK member path" }
            require(paths.add(path)) { "Duplicate APK member" }
        }
    }
    return ApkContainer(this, format, pkg, version, variants)
}

/** Own the outer and selected archives for one query. The block may return partial evidence. */
suspend fun <T> Apk.withSet(
    bytes: ByteArray,
    device: DeviceSpec? = null,
    options: ApkOptions = defaultOptions,
    block: suspend (ApkSet) -> ParseResult<T>,
): ParseResult<T> = tryOpen(bytes, options).useSet(device, block)

/** Borrows the custom input. Only archives opened here are closed. */
suspend fun <T> Apk.withSet(
    input: RandomAccessSource,
    device: DeviceSpec? = null,
    options: ApkOptions = defaultOptions,
    block: suspend (ApkSet) -> ParseResult<T>,
): ParseResult<T> = tryBorrow(input, options).useSet(device, block)

internal suspend fun <T> ParseResult<ApkArchive>.useSet(
    device: DeviceSpec?,
    block: suspend (ApkSet) -> ParseResult<T>,
): ParseResult<T> = flatMap { outer ->
    outer.use {
        it.container().flatMap { container ->
            container.openSet(device).flatMap { opened ->
                opened.use { selected ->
                    currentCoroutineContext().ensureActive()
                    block(selected.set).also { currentCoroutineContext().ensureActive() }
                }
            }
        }
    }
}
