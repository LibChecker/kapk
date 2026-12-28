package io.github.libchecker.kapk

import io.github.libchecker.kapk.io.BudgetExceeded
import io.github.libchecker.kapk.zip.AmbiguousEntry
import kotlinx.coroutines.CancellationException

enum class IssueKind { MALFORMED, MISSING, AMBIGUOUS, UNSUPPORTED, BUDGET, INTEGRITY, IO }

data class ParseIssue(val kind: IssueKind, val message: String)

class ApkException(val issue: ParseIssue, cause: Throwable? = null) : Exception(issue.message, cause)

sealed interface ParseResult<out T> {
    data class Complete<T>(val value: T) : ParseResult<T>
    data class Partial<T>(val value: T, val issues: List<ParseIssue>) : ParseResult<T> {
        init {
            require(issues.isNotEmpty())
        }
    }
    data class Failure(val issue: ParseIssue) : ParseResult<Nothing>

    /** Only complete queries can be used where absence is conclusive. */
    @Throws(Exception::class)
    fun getOrThrow(): T = when (this) {
        is Complete -> value
        is Partial -> throw ApkException(issues.first())
        is Failure -> throw ApkException(issue)
    }
}

internal fun Exception.asIssue(): ParseIssue {
    val kind = when (this) {
        is CancellationException -> throw this
        is ApkException -> return issue
        is BudgetExceeded -> IssueKind.BUDGET
        is AmbiguousEntry -> IssueKind.AMBIGUOUS
        is UnsupportedOperationException -> IssueKind.UNSUPPORTED
        is IllegalArgumentException, is CharacterCodingException -> IssueKind.MALFORMED
        is IllegalStateException, is IndexOutOfBoundsException -> throw this
        else -> IssueKind.IO
    }
    return ParseIssue(kind, message ?: kind.name)
}

internal inline fun <T> parse(block: (MutableList<ParseIssue>) -> T): ParseResult<T> = try {
    val issues = mutableListOf<ParseIssue>()
    val value = block(issues)
    if (issues.isEmpty()) ParseResult.Complete(value) else ParseResult.Partial(value, issues)
} catch (e: Exception) {
    ParseResult.Failure(e.asIssue())
}
