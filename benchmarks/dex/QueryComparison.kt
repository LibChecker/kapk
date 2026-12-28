package io.github.libchecker.kapk

import java.io.File
import java.util.zip.ZipFile
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

internal val measurementLimits = DexLimits(
    maxRecords = 10_000_000,
    maxStringChars = 128 * 1024 * 1024,
    maxCodeUnits = 512L * 1024 * 1024,
)

internal fun File.dexBytes(path: String) = ZipFile(this).use { zip ->
    zip.getInputStream(zip.getEntry(path)).use { it.readBytes() }
}

internal data class Targets(val early: String, val late: String, val method: DexMethodPattern) {
    fun single(text: String) = DexScanQuery(mapOf("single" to listOf(DexClassFilter(strings = setOf(text)))))

    fun batch() = DexScanQuery(
        groups = linkedMapOf(
            "early" to listOf(DexClassFilter(strings = setOf(early))),
            "late" to listOf(DexClassFilter(strings = setOf(late))),
            "method" to listOf(DexClassFilter(methods = setOf(method))),
            "negative" to listOf(DexClassFilter(methods = setOf(method.copy(name = "kapkMissingMethod")))),
        ),
        annotations = DexAnnotationQuery(types = setOf("Lkotlin/Metadata;"), elements = setOf("mv")),
        stringPrefixes = setOf("~~D8", "~~R8"),
    )
}

internal suspend fun targets(bytes: ByteArray): Targets = Dex.open(bytes, limits = measurementLimits).getOrThrow().use { view ->
    val strings = linkedSetOf<Int>()
    val methods = linkedSetOf<Int>()
    view.visitReferenceIds { _, _, _, _, kind, id, _ ->
        if (kind == DexReferenceKind.STRING) strings.add(id)
        if (kind == DexReferenceKind.METHOD) methods.add(id)
        DexVisit.CONTINUE
    }.getOrThrow()
    val method = view.methodAt(methods.last()).getOrThrow()
    Targets(
        view.stringAt(strings.first()).getOrThrow()!!,
        view.stringAt(strings.last()).getOrThrow()!!,
        DexMethodPattern(method.owner, method.name, method.parameters, method.returnType),
    )
}

private data class Reference(val method: Int, val position: Int, val operand: Int)

class QueryComparison {
    @Test
    fun compare() = runBlocking<Unit> {
        val file = fixedInput()
        try {
            val bytes = file.dexBytes("classes7.dex")
            val targets = targets(bytes)
            for ((label, target) in listOf(
                "early" to targets.early,
                "late" to targets.late,
                "miss" to "kapk/absent/marker",
            )) {
                val query = targets.single(target)
                val interests = DexCodeQuery(references = setOf(DexReferenceKind.STRING))
                suspend fun scan(typed: Boolean, log: Boolean): Reference? {
                    Dex.open(bytes, limits = measurementLimits).getOrThrow().use { view ->
                        var hit: Reference? = null
                        val summary = if (typed) {
                            view.visitInstructions(interests) { record ->
                                val ref = record.operand as DexOperand.StringRef
                                if (ref.value == target) {
                                    hit = Reference(record.caller.index, record.codeUnitOffset, ref.index)
                                    DexVisit.STOP
                                } else DexVisit.CONTINUE
                            }.getOrThrow()
                        } else {
                            val result = view.scan(query).getOrThrow()
                            hit = result.matches["single"]?.stringUse?.let {
                                Reference(it.methodIndex, it.codeUnitOffset, it.operandIndex)
                            }
                            result.traversal
                        }
                        if (log) reportDex("single-$label typed=$typed methods=${summary.methods} instructions=${summary.instructions}")
                        return hit
                    }
                }
                val expected = scan(true, true)
                assertEquals(label != "miss", expected != null)
                assertEquals(expected, scan(false, true))
                DexMeasurements("single-$label", 21, 5).compare(
                    "typed", "candidate",
                    { scan(true, false).hashCode().toLong() }, { scan(false, false).hashCode().toLong() },
                )
            }
        } finally {
            file.delete()
        }
    }
}

class IndexComparison {
    @Test
    fun compare() = runBlocking<Unit> {
        val file = fixedInput()
        try {
            val bytes = file.dexBytes("classes7.dex")
            val targets = targets(bytes)
            val queries = listOf(
                targets.single(targets.late),
                DexScanQuery(mapOf("invoke" to listOf(DexClassFilter(methods = setOf(targets.method))))),
            )
            val cap = 4L * 1024 * 1024
            fun digest(result: DexScanResult) = result.matches.hashCode().toLong()
            Dex.open(bytes, limits = measurementLimits).getOrThrow().use { view ->
                val expected = queries.map { view.scan(it).getOrThrow().matches }
                val stats = view.prepareCallerIndex(cap).getOrThrow()
                assertTrue(expected.all { it.isNotEmpty() })
                reportDex("index bytes=${stats.bytes} references=${stats.references} methods=${stats.traversal.methods}")
                for ((i, query) in queries.withIndex()) {
                    val indexed = view.scan(query).getOrThrow()
                    assertTrue(indexed.usedCallerIndex)
                    assertEquals(expected[i], indexed.matches)
                }
            }
            suspend fun repeated(count: Int, indexed: Boolean): Long {
                Dex.open(bytes, limits = measurementLimits).getOrThrow().use { view ->
                    if (indexed) view.prepareCallerIndex(cap).getOrThrow()
                    var total = 0L
                    repeat(count) { i ->
                        total = total * 31 + digest(view.scan(queries[i % queries.size]).getOrThrow())
                    }
                    return total
                }
            }
            for (count in listOf(1, 2, 4, 8, 16)) {
                DexMeasurements("repeat-$count", 21, 5).compare(
                    "stream", "build+index", { repeated(count, false) }, { repeated(count, true) },
                )
            }
            Dex.open(bytes, limits = measurementLimits).getOrThrow().use { stream ->
                Dex.open(bytes, limits = measurementLimits).getOrThrow().use { indexed ->
                    indexed.prepareCallerIndex(cap).getOrThrow()
                    DexMeasurements("repeat-warm", 21, 5).compare(
                        "stream", "index", { digest(stream.scan(queries[0]).getOrThrow()) },
                        { digest(indexed.scan(queries[0]).getOrThrow()) },
                    )
                }
            }
        } finally {
            file.delete()
        }
    }
}
