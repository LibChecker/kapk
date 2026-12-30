package io.github.libchecker.kapk.elf

import io.github.libchecker.kapk.ElfSymbol
import io.github.libchecker.kapk.ElfSymbolLimits
import io.github.libchecker.kapk.ElfSymbolSummary
import io.github.libchecker.kapk.ElfSymbolTable
import io.github.libchecker.kapk.ElfSymbolVisitor
import io.github.libchecker.kapk.ElfTableAction
import io.github.libchecker.kapk.ElfTableKind
import io.github.libchecker.kapk.IssueKind
import io.github.libchecker.kapk.ParseIssue
import io.github.libchecker.kapk.binary.DexPageInput
import io.github.libchecker.kapk.binary.MemoryInput
import io.github.libchecker.kapk.binary.checkedInt
import io.github.libchecker.kapk.io.BudgetExceeded
import io.github.libchecker.kapk.io.Limit
import io.github.libchecker.kapk.io.checkRange
import io.github.libchecker.kapk.userCallback
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal class ElfSymbolReader(private val header: ElfHeader, limits: ElfSymbolLimits) {
    private var symbolsLeft = limits.maxSymbols
    private var bytesLeft = limits.maxNameBytes

    suspend fun visit(visitor: ElfSymbolVisitor, issues: MutableList<ParseIssue>? = null): ElfSymbolSummary = with(header) {
        load()
        if (shoff == 0L) {
            require(sections == 0)
            return ElfSymbolSummary(false, false, true)
        }
        val width = if (wide) 64 else 40
        require(shoff >= (if (wide) 64 else 52) && shsize >= width)
        suspend fun section(index: Int) = input.read(shoff + index.toLong() * shsize, width)
        val zero = section(0)
        require(zero.u32() == 0L && zero.u32() == 0L)
        val count = if (sections != 0) sections else {
            zero.seek(if (wide) 32 else 20)
            zero.word().checkedInt()
        }
        require(count > 0)
        if (count > 65536) throw BudgetExceeded(Limit.ENTRIES)
        checkRange(size, shoff, count.toLong() * shsize)

        var static = false
        val context = currentCoroutineContext()
        val prefixes = userCallback { visitor.namePrefixes().toTypedArray() }
        val memory = (input as? MemoryInput)?.cursor()
        val pages = input as? DexPageInput
        for (i in 1 until count) {
            context.ensureActive()
            val record = section(i)
            record.skip(4)
            val kind = when (record.u32()) {
                2L -> ElfTableKind.SYMTAB
                11L -> ElfTableKind.DYNSYM
                else -> continue
            }
            if (kind == ElfTableKind.SYMTAB) static = true
            val table = ElfSymbolTable(i, kind)
            val stopped = ElfSymbolSummary(true, true.takeIf { static }, false)
            val action = userCallback { visitor.table(table) }
            context.ensureActive()
            when (action) {
                ElfTableAction.STOP -> return stopped
                ElfTableAction.SKIP -> continue
                ElfTableAction.VISIT -> Unit
            }
            record.seek(if (wide) 24 else 16)
            val start = record.word()
            val length = record.word()
            val link = record.u32().checkedInt()
            record.seek(if (wide) 56 else 36)
            val step = record.word()
            val symbolSize = if (wide) 24 else 16
            require(step >= symbolSize && length % step == 0L && link in 1 until count)
            checkRange(size, start, length)
            val strings = section(link)
            strings.skip(4)
            require(strings.u32() == 3L) { "Expected SHT_STRTAB" }
            strings.seek(if (wide) 24 else 16)
            val base = strings.word()
            val bytes = strings.word()
            checkRange(size, base, bytes)
            var at = start
            while (at < start + length) {
                context.ensureActive()
                if (symbolsLeft-- <= 0) throw BudgetExceeded(Limit.ENTRIES)
                // Finish the fixed record before reusing the cursor for its variable-length name.
                val symbol = when {
                    memory != null -> memory.apply { seek(at.toInt()) }
                    pages != null -> pages.cursor(0, at, symbolSize)
                    else -> input.read(at, symbolSize)
                }
                val index = symbol.u32()
                require(index < bytes)
                if (!wide) symbol.skip(8)
                val info = symbol.readU8()
                symbol.skip(1)
                val sectionIndex = symbol.u16()
                if (sectionIndex in count until 0xff00) {
                    require(issues != null) { "Invalid symbol section index $sectionIndex at $at" }
                    // This index is never dereferenced. Bound diagnostics even for an entire damaged table.
                    if (issues.isEmpty()) issues.add(ParseIssue(IssueKind.MALFORMED,
                        "Invalid symbol section index $sectionIndex at $at, using nonzero definition flags"))
                }
                val offset = base + index
                val available = bytes - index
                val width = minOf(available, bytesLeft.toLong(), 65536L).toInt()
                if (width == 0) throw BudgetExceeded(Limit.STRINGS)
                val source = when {
                    memory != null -> memory.apply { seek(offset.toInt()) }
                    pages != null -> pages.cursor(1, offset, 1)
                    else -> input.read(offset, minOf(width, 128))
                }
                val n = source.asciiLength(minOf(width, source.remaining, 4096))
                at += step
                val name = if (n < 0) {
                    // Validate the full string even on a prefix mismatch or across a page boundary.
                    val decoded = name(offset, available)
                    if (prefixes.isNotEmpty() && prefixes.none { decoded.startsWith(it) }) continue
                    decoded
                } else {
                    bytesLeft -= n + 1
                    if (prefixes.isNotEmpty() && prefixes.none { source.startsWithAscii(it, n) }) continue
                    source.readUtf8(n)
                }
                val value = ElfSymbol(table, name, info ushr 4, info and 15, sectionIndex != 0)
                val more = userCallback { visitor.symbol(value) }
                context.ensureActive()
                if (!more) return stopped
            }
        }
        ElfSymbolSummary(true, static, true)
    }

    private suspend fun name(offset: Long, available: Long): String {
        val limit = minOf(available, bytesLeft.toLong(), 65536L).toInt()
        var n = 0
        while (n < limit) {
            currentCoroutineContext().ensureActive()
            val block = header.input.read(offset + n, minOf(128, limit - n))
            while (block.remaining != 0) {
                if (block.readU8() == 0) {
                    val length = n + block.position - 1
                    bytesLeft -= length + 1
                    val source = if (n == 0) block.apply { seek(0) } else header.input.read(offset, length)
                    return source.readUtf8(length)
                }
            }
            n += block.size
        }
        if (limit < available) throw BudgetExceeded(Limit.STRINGS)
        throw IllegalArgumentException("Unterminated ELF symbol")
    }
}
