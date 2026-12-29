package io.github.libchecker.kapk

import io.github.libchecker.kapk.dex.AnnotationReader
import io.github.libchecker.kapk.dex.ClassProjection
import io.github.libchecker.kapk.dex.DexAccess
import kotlinx.coroutines.currentCoroutineContext

enum class DexAnnotationSite { CLASS, FIELD, METHOD, PARAMETER }
enum class DexVisibility { BUILD, RUNTIME, SYSTEM }

data class DexAnnotationQuery(
    val sites: Set<DexAnnotationSite> = setOf(DexAnnotationSite.CLASS),
    val types: Set<String>? = null,
    val elements: Set<String>? = null,
    val owners: Set<String>? = null,
)

/** memberIndex is a field ID for fields and a method ID for methods and parameters. */
data class DexAnnotation(
    val owner: String,
    val site: DexAnnotationSite,
    val memberIndex: Int?,
    val parameterIndex: Int?,
    val visibility: DexVisibility,
    val type: String,
    val elements: Map<String, DexValue>,
)

enum class DexReferenceKind { PROTOTYPE, METHOD_HANDLE, FIELD, METHOD, ENUM, TYPE, STRING, CALL_SITE }

sealed interface DexValue {
    data class ByteValue(val value: Byte) : DexValue
    data class ShortValue(val value: Short) : DexValue
    data class CharValue(val value: Char) : DexValue
    data class IntValue(val value: Int) : DexValue
    data class LongValue(val value: Long) : DexValue
    data class FloatValue(val value: Float) : DexValue
    data class DoubleValue(val value: Double) : DexValue
    data class BooleanValue(val value: Boolean) : DexValue
    data class Text(val value: String) : DexValue
    data class Type(val descriptor: String) : DexValue
    data class Reference(val kind: DexReferenceKind, val index: Int) : DexValue
    data class ArrayValue(val values: List<DexValue>) : DexValue
    data class AnnotationValue(val type: String, val elements: Map<String, DexValue>) : DexValue
    data object Null : DexValue
}

/** A null filter selects all values. Element filtering applies only to the outer annotation. */
@Throws(Exception::class)
suspend fun DexView.annotations(query: DexAnnotationQuery = DexAnnotationQuery()): ParseResult<List<DexAnnotation>> =
    parse {
        val reader = AnnotationReader(access(), query)
        buildList { reader.visit { add(it) } }
    }

/** Visit projected values without retaining a list. A failure may follow earlier callbacks. */
@Throws(Exception::class)
suspend fun DexView.visitAnnotations(
    query: DexAnnotationQuery = DexAnnotationQuery(),
    onClass: DexClassProgress? = null,
    visit: (DexAnnotation) -> Unit,
): ParseResult<Unit> = parse {
    AnnotationReader(access(), query).visit(onClass) { annotation -> userCallback { visit(annotation) } }
}

/**
 * Visit [element] on class annotations of [annotationType] (a DEX descriptor). Missing and
 * non-array values produce no callback. Each array contains only its direct VALUE_INT entries,
 * in declaration order. The caller owns the array. A failure may follow earlier callbacks.
 */
@Throws(Exception::class)
suspend fun DexView.visitClassIntArrays(
    annotationType: String,
    element: String,
    onClass: DexClassProgress? = null,
    visit: (owner: String, values: IntArray) -> Unit,
): ParseResult<Unit> = parse {
    intArrays.read(access(), annotationType, element, onClass, visit)
}

// Choose the input strategy when opening a view. Byte-array consumers need no paged decoder.
internal interface ClassIntArrays {
    suspend fun read(
        dex: DexAccess,
        type: String,
        element: String,
        progress: DexClassProgress?,
        visit: (String, IntArray) -> Unit,
    )
}

internal object ResidentIntArrays : ClassIntArrays {
    override suspend fun read(
        dex: DexAccess,
        type: String,
        element: String,
        progress: DexClassProgress?,
        visit: (String, IntArray) -> Unit,
    ) {
        val projection = ClassProjection.forClass(dex, type, currentCoroutineContext())
        projection.intArrays(element, progress, visit)
    }
}

internal object PagedIntArrays : ClassIntArrays {
    override suspend fun read(
        dex: DexAccess,
        type: String,
        element: String,
        progress: DexClassProgress?,
        visit: (String, IntArray) -> Unit,
    ) {
        val query = DexAnnotationQuery(types = setOf(type), elements = setOf(element))
        AnnotationReader(dex, query).visit(progress) { annotation ->
            val array = annotation.elements[element] as? DexValue.ArrayValue ?: return@visit
            val values = array.values.mapNotNull { (it as? DexValue.IntValue)?.value }.toIntArray()
            userCallback { visit(annotation.owner, values) }
        }
    }
}
