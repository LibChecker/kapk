package io.github.libchecker.kapk

import io.github.libchecker.kapk.io.BudgetExceeded
import io.github.libchecker.kapk.io.Limit

/** Direct declarations in document order. Attribute names may recur on different elements. */
data class ManifestElement(val tag: String, val attributes: List<XmlAttribute>)

private val attributeScopes = setOf("manifest", "uses-sdk", "application", "overlay")

/**
 * Read selected keys without creating a component model or requiring an APK identity.
 * An empty names set selects all attributes. The caller controls precedence between scopes.
 */
@Throws(Exception::class)
suspend fun BinaryXml.manifestAttributes(
    xml: ByteArray,
    names: Set<String> = emptySet(),
    elements: Set<String> = attributeScopes,
): ParseResult<List<ManifestElement>> = parse { issues ->
    require(attributeScopes.containsAll(elements)) { "Unsupported manifest scope" }
    fun selected(depth: Int, tag: XmlName) =
        tag.namespace == null && tag.local in elements && depth == (if (tag.local == "manifest") 0 else 1)
    val result = mutableListOf<ManifestElement>()
    decode(
        xml,
        ::selected,
        { _, _, name -> names.isEmpty() || name.local in names },
        { name, line ->
            if (issues.size >= 1024) throw BudgetExceeded(Limit.NODES)
            issues += ParseIssue(IssueKind.MALFORMED, "Invalid ${name.local} at line $line")
        },
    ) { event ->
        if (event is XmlEvent.Start) {
            if (event.depth == 0) require(event.name == XmlName(null, "manifest")) { "Expected manifest root" }
            if (selected(event.depth, event.name)) {
                result.add(ManifestElement(event.name.local, event.attributes))
            }
        }
    }
    result
}

/** A locale can be a string literal or a reference to a string supplied by another split. */
data class LocaleConfig(val defaultLocale: AndroidValue?, val locales: List<AndroidValue>)

@Throws(Exception::class)
suspend fun BinaryXml.localeConfig(xml: ByteArray): ParseResult<LocaleConfig> = parse { issues ->
    var defaultLocale: AndroidValue? = null
    val locales = mutableListOf<AndroidValue>()
    fun invalid(line: Long) {
        if (issues.size >= 1024) throw BudgetExceeded(Limit.NODES)
        issues += ParseIssue(IssueKind.MALFORMED, "Invalid locale declaration at line $line")
    }
    decode(
        xml,
        { depth, tag -> depth == 0 || (depth == 1 && tag == XmlName(null, "locale")) },
        { _, _, _ -> true },
        { _, line -> invalid(line) },
    ) { event ->
        if (event !is XmlEvent.Start) return@decode
        val root = event.depth == 0
        if (root) require(event.name == XmlName(null, "locale-config"))
        else if (event.depth != 1 || event.name != XmlName(null, "locale")) return@decode
        val matching = event.attributes.filter {
            if (root) it.matchesAndroid("defaultLocale", 0x01010688)
            else it.matchesAndroid("name", 0x01010003)
        }
        if (root && matching.isEmpty()) return@decode
        val value = matching.singleOrNull()?.value
        if (value == null || (value.text.isNullOrBlank() && (value.reference ?: 0) == 0)) {
            invalid(event.line)
        } else if (root) {
            defaultLocale = value
        } else {
            if (locales.size >= 4096) throw BudgetExceeded(Limit.ENTRIES)
            locales += value
        }
    }
    LocaleConfig(defaultLocale, locales)
}

@Throws(Exception::class)
suspend fun ApkArchive.readManifestAttributes(
    names: Set<String> = emptySet(),
    elements: Set<String> = attributeScopes,
): ParseResult<List<ManifestElement>> {
    val xml = parse {
        zip.readBytes(requireEntry("AndroidManifest.xml"), minOf(options.maxBufferBytes, options.maxManifestBytes))
    }
    if (xml is ParseResult.Failure) return xml
    return BinaryXml.manifestAttributes(xml.getOrThrow(), names, elements)
}
