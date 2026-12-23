package dev.stride.reader

import kotlinx.coroutines.CancellationException

import java.io.IOException

class LoginRequired : IOException()
class HttpFailure(val status: Int, val detail: String? = null) : IOException()

// The user signed out or changed the account while the request was running.
class StaleSession : CancellationException("Another session")

// Strava did not take the form: it answered with a page, or led somewhere else than after a success.
class FormRejected(val form: String, val reason: String) : IOException("$form: $reason")

// The website answered, but a page or response no longer has the shape a parser expects.
// parser names the reader ("feed", "feed.entry"); reason is the exception class, never text from the site.
class MarkupError(val parser: String, val reason: String? = null, cause: Throwable? = null) :
    IllegalStateException("Unexpected markup in $parser" + (reason?.let { ": $it" } ?: ""), cause)

enum class FailureKind { LOGIN, HTTP, NETWORK, MARKUP, REJECTED, UNKNOWN }

/** Why a request or a parser failed, for the screens and the probes. */
data class Failure(
    val kind: FailureKind,
    val status: Int? = null,
    val parser: String? = null,
    val reason: String? = null
) {
    val message: String get() = when (kind) {
        FailureKind.LOGIN -> localized(ModelText.LOGIN_REQUIRED)
        FailureKind.HTTP -> "HTTP $status"
        FailureKind.NETWORK -> localized(ModelText.NETWORK_ERROR)
        FailureKind.MARKUP -> localized(ModelText.PAGE_CHANGED) + (parser?.let { " ($it)" } ?: "")
        FailureKind.REJECTED -> localized(ModelText.CHANGES_REJECTED)
        FailureKind.UNKNOWN -> localized(ModelText.UNKNOWN_FORMAT)
    }

    // Probe output: kinds and names only, no response text.
    fun report(): Map<String, Any?> = mapOf("kind" to kind.name.lowercase(), "status" to status,
        "parser" to parser, "reason" to reason)

    companion object {
        fun of(failure: Throwable): Failure = when (failure) {
            is LoginRequired -> Failure(FailureKind.LOGIN)
            is HttpFailure -> Failure(FailureKind.HTTP, status = failure.status)
            is MarkupError -> Failure(FailureKind.MARKUP, parser = failure.parser, reason = failure.reason)
            is FormRejected -> Failure(FailureKind.REJECTED, parser = failure.form, reason = failure.reason)
            is IOException -> Failure(FailureKind.NETWORK, reason = failure.javaClass.simpleName)
            else -> Failure(FailureKind.UNKNOWN, reason = failure.javaClass.simpleName)
        }
    }
}

data class MarkupIssue(val parser: String, val reason: String)

fun List<MarkupIssue>.report(): Map<String, Int> =
    groupingBy { "${it.parser}: ${it.reason}" }.eachCount().toSortedMap()

// Rows a parser had to skip. They are counted for the screen and the probes instead of disappearing.
class MarkupIssues {
    private val list = mutableListOf<MarkupIssue>()
    val items: List<MarkupIssue> get() = list.toList()

    fun <T> row(parser: String, block: () -> T): T? = try {
        block()
    } catch (e: Exception) {
        list += MarkupIssue(parser, e.javaClass.simpleName)
        null
    }
}

/**
 * A request the screen can do without, such as a country lookup or a map preview. Unlike runCatching it
 * lets cancellation and an expired login through, and the failure is logged instead of vanishing.
 */
suspend fun <T> optional(what: String, block: suspend () -> T): T? = try {
    block()
} catch (e: CancellationException) {
    throw e
} catch (e: LoginRequired) {
    throw e
} catch (e: Exception) {
    Debug.log("$what: ${Debug.failure(e)}")
    null
}

// Runs a whole-page parser and turns any unexpected shape into a MarkupError named after it.
inline fun <T> markup(parser: String, block: () -> T): T = try {
    block()
} catch (e: MarkupError) {
    throw e
} catch (e: Exception) {
    throw MarkupError(parser, e.javaClass.simpleName, e)
}

fun detailError(failure: Throwable) = Failure.of(failure).message
