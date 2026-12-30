package io.github.libchecker.kapk

import io.github.libchecker.kapk.zip.ZipFixture
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import okio.Buffer
import okio.ForwardingSink
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlin.test.*

class ElfFileTest {
    @Test fun stagedInputIsPagedAndInflatedOnlyOnce() = runBlocking<Unit> {
        val dir = Files.createTempDirectory("kapk-elf").toFile()
        try {
            val original = elf64Fixture()
            val expected = mutableListOf<ElfSymbol>()
            Elf.visitSymbols(original) { expected.add(it) }.getOrThrow()
            val zip = File(dir, "test.zip")
            val sizes = listOf(1048575, 1048577, Apk.defaultOptions.maxBufferBytes + 1)
            ZipOutputStream(zip.outputStream()).use { out ->
                val zeros = ByteArray(8192)
                for (size in sizes) {
                    out.putNextEntry(ZipEntry("$size.so"))
                    out.write(original)
                    var left = size - original.size
                    while (left > 0) {
                        val n = minOf(left, zeros.size)
                        out.write(zeros, 0, n)
                        left -= n
                    }
                    out.closeEntry()
                }
            }
            Apk.open(zip, ApkOptions(maxBufferBytes = 1048576)).use { apk ->
                for (entry in apk.entries().getOrThrow()) {
                    val before = apk.session.budget.outputLeft
                    val symbols = mutableListOf<ElfSymbol>()
                    suspend fun read(view: ElfDetails): ParseResult<ElfSymbolSummary> {
                        assertEquals(3, view.layout().getOrThrow().loads.size)
                        assertEquals(2, view.needed().getOrThrow().size)
                        return view.visitSymbols { symbols.add(it) }
                    }
                    if (entry.size <= 1048576) apk.withElfDetails(entry, ::read).getOrThrow()
                    else {
                        assertEquals(IssueKind.BUDGET, apk.elfNeeded(entry).issues.single().kind)
                        val file = File(dir, entry.name!!)
                        apk.stageElf(entry, file).getOrThrow()
                        assertEquals(entry.size, file.length())
                        assertEquals(IssueKind.IO, apk.stageElf(entry, file).issues.single().kind)
                        Elf.withDetails(file, ApkOptions(inputBytes = 8192), ::read).getOrThrow()
                        assertFailsWith<CancellationException> {
                            Elf.visitSymbols(file) { throw CancellationException("stop") }
                        }
                        assertEquals(IssueKind.BUDGET, Elf.layout(file, ApkOptions(inputBytes = 1)).issues.single().kind)
                        assertTrue(file.delete())
                    }
                    assertEquals(expected, symbols)
                    assertEquals(entry.size, before - apk.session.budget.outputLeft)
                }
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun failuresAndCancellationCloseTheStagingSink() = runBlocking<Unit> {
        Apk.open(ZipFixture(member("a", elf64Fixture(), true)).bytes).use { apk ->
            val entry = apk.entries().getOrThrow().single()
            for (mode in listOf("write", "close", "cancel")) {
                var closed = false
                val sink = object : ForwardingSink(Buffer()) {
                    override fun write(source: Buffer, byteCount: Long) {
                        when (mode) {
                            "write" -> throw IOException("No space")
                            "cancel" -> throw CancellationException("cancel")
                            else -> super.write(source, byteCount)
                        }
                    }
                    override fun close() {
                        closed = true
                        if (mode == "close") throw IOException("Close failed")
                        super.close()
                    }
                }
                if (mode == "cancel") assertFailsWith<CancellationException> { apk.stageElfTo(entry) { sink } }
                else assertEquals(IssueKind.IO, apk.stageElfTo(entry) { sink }.issues.single().kind)
                assertTrue(closed)
            }
        }
    }

    @Test fun sparseSectionHeadersCanReferBackToEarlyStrings() = runBlocking<Unit> {
        val file = File.createTempFile("kapk", ".so")
        try {
            val bytes = elf64Fixture()
            val table = java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN).getLong(40)
            val far = 100L shl 20
            RandomAccessFile(file, "rw").use {
                it.write(bytes)
                it.seek(40)
                it.writeLong(java.lang.Long.reverseBytes(far))
                it.seek(far)
                it.write(bytes, table.toInt(), bytes.size - table.toInt())
            }
            assertEquals(Elf.visitSymbols(bytes) { true }, Elf.visitSymbols(file, ApkOptions(inputBytes = 16384)) { true })
            RandomAccessFile(file, "rw").use { it.setLength(far + 64) }
            assertIs<ParseResult.Failure>(Elf.visitSymbols(file) { true })
        } finally {
            file.delete()
        }
    }

    @Test fun stagingVerifiesCrcAndBudgetsForBlockAndFallbackSources() = runBlocking<Unit> {
        val bytes = elf64Fixture().copyOf(60000)
        val fixture = ZipFixture(member("elf", bytes, true))
        val corrupt = fixture.bytes.copyOf().apply { this[fixture.central - 1] = 1 }
        for (borrowed in listOf(false, true)) {
            suspend fun open(data: ByteArray, options: ApkOptions = Apk.defaultOptions) =
                if (!borrowed) Apk.open(data, options) else Apk.borrow(object : RandomAccessSource {
                    override val size = data.size.toLong()
                    override suspend fun readAt(offset: Long, count: Int) =
                        data.copyOfRange(offset.toInt(), offset.toInt() + count)
                }, options)
            open(fixture.bytes).use { apk ->
                val sink = Buffer()
                apk.stageElfTo(apk.entries().getOrThrow().single()) { sink }.getOrThrow()
                assertContentEquals(bytes, sink.readByteArray())
            }
            open(corrupt).use { apk ->
                val result = apk.stageElfTo(apk.entries().getOrThrow().single()) { Buffer() }
                assertEquals(IssueKind.INTEGRITY, result.issues.single().kind)
            }
            open(fixture.bytes, ApkOptions(outputBytes = 1)).use { apk ->
                val sink = Buffer()
                val result = apk.stageElfTo(apk.entries().getOrThrow().single()) { sink }
                assertEquals(IssueKind.BUDGET, result.issues.single().kind)
                assertEquals(0L, sink.size)
                assertEquals(0L, apk.session.budget.outputLeft)
            }
        }
    }
}
