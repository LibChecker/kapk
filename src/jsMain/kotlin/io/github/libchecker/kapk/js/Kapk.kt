@file:OptIn(ExperimentalJsExport::class)

package io.github.libchecker.kapk.js

import io.github.libchecker.kapk.Apk
import io.github.libchecker.kapk.ApkArchive
import io.github.libchecker.kapk.ApkManifest
import io.github.libchecker.kapk.DeviceSpec
import io.github.libchecker.kapk.DexFile
import io.github.libchecker.kapk.ElfInfo
import io.github.libchecker.kapk.ManifestComponent
import io.github.libchecker.kapk.ManifestQuery
import io.github.libchecker.kapk.NativeLibrary
import io.github.libchecker.kapk.OpenedApkSet
import io.github.libchecker.kapk.SigningInfo
import io.github.libchecker.kapk.container
import io.github.libchecker.kapk.dexFiles
import io.github.libchecker.kapk.dexIndex
import io.github.libchecker.kapk.elf
import io.github.libchecker.kapk.nativeLibraries
import io.github.libchecker.kapk.open
import io.github.libchecker.kapk.signingInfo
import io.github.libchecker.kapk.zip.ZipEntry
import kotlin.js.Promise
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.promise
import org.khronos.webgl.Int8Array
import org.khronos.webgl.Uint8Array
import org.w3c.files.Blob

private val opener = CoroutineScope(Dispatchers.Default + SupervisorJob())

/** Open a browser File or Blob using range reads. */
@JsExport
fun open(file: Blob): Promise<Archive> = opener.promise { Archive(Apk.open(file)) }

/** Copy a Uint8Array into a stable Blob before opening it. */
@JsExport
fun openBytes(bytes: Uint8Array): Promise<Archive> = open(Blob(arrayOf(bytes)))

@JsExport
class Archive internal constructor(private val apk: ApkArchive) {
    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())

    private val children = mutableSetOf<ArchiveSet>()

    fun variants(): Promise<Array<Variant>> = scope.promise {
        apk.container().getOrThrow().variants.map { Variant(it.number, it.paths.toTypedArray()) }.toTypedArray()
    }

    fun openSet(
        device: Device? = null,
        variant: Int? = null,
        paths: Array<String>? = null,
    ): Promise<ArchiveSet> = scope.promise {
        val container = apk.container().getOrThrow()
        val opened = container.openSet(device?.spec(), variant, paths?.toSet()).getOrThrow()
        ArchiveSet(opened) { children.remove(it) }.also { children.add(it) }
    }

    fun readManifest(full: Boolean = false): Promise<Manifest> = scope.promise {
        Manifest(apk.readManifest(if (full) ManifestQuery.Full else ManifestQuery.Basic).getOrThrow())
    }

    fun entries(): Promise<Array<Entry>> = scope.promise {
        val entries = apk.zip.index().entries
        Array(entries.size) { Entry(entries[it]) }
    }

    fun readEntry(path: String): Promise<Uint8Array> = scope.promise {
        val bytes = apk.readEntry(path).getOrThrow().unsafeCast<Int8Array>()
        Uint8Array(bytes.buffer, bytes.byteOffset, bytes.length)
    }

    fun locales(): Promise<Array<String>> = scope.promise {
        apk.resources.locales().getOrThrow().toTypedArray()
    }

    fun resolveString(id: Int, locale: String? = null, fallback: Boolean = true): Promise<String?> = scope.promise {
        apk.resources.resolveString(id, locale, fallback).getOrThrow()
    }

    fun nativeLibraries(): Promise<Array<Library>> = scope.promise {
        apk.nativeLibraries().getOrThrow().map(::Library).toTypedArray()
    }

    fun readElf(path: String): Promise<Elf> = scope.promise { Elf(apk.elf(path).getOrThrow()) }

    fun dexFiles(): Promise<Array<Dex>> = scope.promise {
        apk.dexFiles().getOrThrow().map(::Dex).toTypedArray()
    }

    fun classDescriptors(path: String = "classes.dex", headerOffset: Double = 0.0): Promise<Array<String>> =
        scope.promise {
            require(headerOffset in 0.0..4294967295.0 && headerOffset % 1.0 == 0.0)
            apk.dexIndex(path, headerOffset = headerOffset.toLong()).getOrThrow().classes.orEmpty().toTypedArray()
        }

    fun signingInfo(): Promise<Signing> = scope.promise { Signing(apk.signingInfo().getOrThrow()) }

    fun close() {
        scope.cancel()
        for (child in children.toList()) child.close()
        apk.close()
    }
}

@JsExport
class Manifest internal constructor(info: ApkManifest) {
    val packageName = info.identity.packageName
    val splitName = info.identity.splitName
    /** Decimal string so the high 32 bits survive a JavaScript round trip. */
    val versionCode = info.identity.versionCode?.toString()
    val versionName = info.identity.versionName?.text
    val minSdk = info.sdk?.min?.integer
    val targetSdk = info.sdk?.target?.integer
    val label = info.application?.label?.text
    val labelId = info.application?.label?.reference
    val iconId = info.application?.icon?.reference
    val permissions = info.permissions?.map { it.name }?.toTypedArray()
    val components = info.components?.map(::Component)?.toTypedArray()
}

@JsExport
class Component internal constructor(component: ManifestComponent) {
    val kind = component.kind.name
    val name = component.qualifiedName
    val exported = component.exported
    val enabled = component.enabled
}

@JsExport
class Entry internal constructor(entry: ZipEntry) {
    val name = entry.name
    val method = entry.method
    val size = entry.size.toString()
    val compressedSize = entry.compressedSize.toString()
    val crc32 = entry.crc32.toDouble()
}

@JsExport
class Library internal constructor(lib: NativeLibrary) {
    val path = lib.path
    val abi = lib.abi
    val dataOffset = lib.dataOffset.toString()
    val zipAligned16KiB = lib.zipAligned16KiB
}

@JsExport
class Elf internal constructor(elf: ElfInfo) {
    val bits = elf.bits
    val machine = elf.machine
    val soname = elf.soname
    val needed = elf.needed.toTypedArray()
    val buildId = elf.buildId
    val loadAligned16KiB = elf.loadAligned16KiB
}

@JsExport
class Dex internal constructor(file: DexFile) {
    val path = file.path
    val version = file.header.version
    val headerOffset = file.header.headerOffset.toDouble()
    val classes = file.header.classes
    val methods = file.header.methods
    val fields = file.header.fields
}

@JsExport
class Signing internal constructor(info: SigningInfo) {
    val schemes = info.detectedSchemes.map { it.name }.toTypedArray()
    val verification = info.verification.name
}

@JsExport
class Variant internal constructor(val number: Int, val paths: Array<String>)

@JsExport
class Device(
    val sdk: Int,
    val abis: Array<String> = emptyArray(),
    val densityDpi: Int? = null,
    val locales: Array<String> = emptyArray(),
    val modules: Array<String> = emptyArray(),
) {
    internal fun spec() = DeviceSpec(sdk, abis.toList(), densityDpi, locales.toList(), modules.toSet())
}

@JsExport
class ArchiveSet internal constructor(
    private val opened: OpenedApkSet,
    private val onClose: (ArchiveSet) -> Unit,
) {
    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private val members = opened.set.members.map { Archive(it.archive) }
    val base = members.first()
    val splits = members.drop(1).toTypedArray()
    val paths = opened.paths.toTypedArray()

    fun locales(): Promise<Array<String>> = scope.promise {
        opened.set.locales().getOrThrow().toTypedArray()
    }

    fun resolveString(id: Int, locale: String? = null, fallback: Boolean = true): Promise<String?> = scope.promise {
        opened.set.resolve(id, locale, fallback).getOrThrow()?.value?.text
    }

    fun close() {
        scope.cancel()
        for (member in members) member.close()
        opened.close()
        onClose(this)
    }
}
