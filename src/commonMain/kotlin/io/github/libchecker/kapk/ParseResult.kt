package io.github.libchecker.kapk

import io.github.libchecker.kapk.io.BudgetExceeded
import io.github.libchecker.kapk.zip.AmbiguousEntry
import kotlinx.coroutines.CancellationException

enum class IssueKind { MALFORMED, MISSING, AMBIGUOUS, UNSUPPORTED, BUDGET, INTEGRITY, IO }

data class ParseIssue(val kind: IssueKind, val message: String)

class ApkException(val issue: ParseIssue, cause: Throwable? = null) : Exception(issue.message, cause)

sealed interface ParseResult<out T> {
    val isComplete: Boolean get() = this is Complete
    val isPartial: Boolean get() = this is Partial
    val issues: List<ParseIssue>

    data class Complete<T>(val value: T) : ParseResult<T> {
        override val issues: List<ParseIssue> get() = emptyList()
    }
    data class Partial<T>(val value: T, override val issues: List<ParseIssue>) : ParseResult<T> {
        init {
            require(issues.isNotEmpty())
        }
    }
    data class Failure(val issue: ParseIssue, val priorIssues: List<ParseIssue> = emptyList()) : ParseResult<Nothing> {
        override val issues get() = priorIssues + issue
    }

    fun getOrNull(): T? = (this as? Complete)?.value

    /** Explicitly accept partial evidence. Check completeness before inferring absence. */
    fun valueOrNull(): T? = when (this) {
        is Complete -> value
        is Partial -> value
        is Failure -> null
    }

    /** Only complete queries can be used where absence is conclusive. */
    @Throws(Exception::class)
    fun getOrThrow(): T = when (this) {
        is Complete -> value
        is Partial -> throw ApkException(issues.first())
        is Failure -> throw ApkException(issue)
    }
}

internal class UserCallbackFailure(val original: Exception) : Exception()

internal inline fun <T> userCallback(block: () -> T): T = try {
    block()
} catch (e: Exception) {
    throw UserCallbackFailure(e)
}

internal fun Exception.asIssue(): ParseIssue {
    val kind = when (this) {
        is CancellationException -> throw this
        is UserCallbackFailure -> throw original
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

inline fun <T> ParseResult<T>.getOrElse(fallback: (List<ParseIssue>) -> T): T =
    if (this is ParseResult.Complete) value else fallback(issues)

inline fun <T, R> ParseResult<T>.map(transform: (T) -> R): ParseResult<R> = when (this) {
    is ParseResult.Complete -> ParseResult.Complete(transform(value))
    is ParseResult.Partial -> ParseResult.Partial(transform(value), issues)
    is ParseResult.Failure -> this
}

inline fun <T, R> ParseResult<T>.flatMap(transform: (T) -> ParseResult<R>): ParseResult<R> = when (this) {
    is ParseResult.Complete -> transform(value)
    is ParseResult.Failure -> this
    is ParseResult.Partial -> when (val next = transform(value)) {
        is ParseResult.Complete -> ParseResult.Partial(next.value, issues)
        is ParseResult.Partial -> ParseResult.Partial(next.value, issues + next.issues)
        is ParseResult.Failure -> ParseResult.Failure(next.issue, issues + next.priorIssues)
    }
}

inline fun <T> ParseResult<T>.onComplete(action: (T) -> Unit): ParseResult<T> = apply {
    if (this is ParseResult.Complete) action(value)
}

inline fun <T> ParseResult<T>.onPartial(action: (T, List<ParseIssue>) -> Unit): ParseResult<T> = apply {
    if (this is ParseResult.Partial) action(value, issues)
}

inline fun <T> ParseResult<T>.onFailure(action: (ParseIssue) -> Unit): ParseResult<T> = apply {
    if (this is ParseResult.Failure) action(issue)
}
