package dev.stride.reader

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException

/**
 * Runs one request of a screen. Cancellation passes through, an expired login goes to [expired],
 * any other failure comes back with its reason. Screens no longer repeat this try/catch.
 */
internal suspend fun <T> guarded(expired: () -> Unit, block: suspend () -> T): Result<T> = try {
    Result.success(block())
} catch (e: CancellationException) {
    throw e
} catch (e: LoginRequired) {
    expired()
    Result.failure(e)
} catch (e: Exception) {
    // Unit tests have no Android log.
    runCatching { Debug.log("Загрузка: ${Debug.failure(e)}") }
    Result.failure(e)
}

/**
 * A user action such as a kudo or a comment. On failure [fail] gets "what (reason)" for the screen,
 * an expired login goes to [expired]. Null means the action did not happen.
 */
internal suspend fun <T> action(expired: () -> Unit, what: String, fail: (String) -> Unit, block: suspend () -> T): T? {
    val result = guarded(expired, block)
    val failure = result.exceptionOrNull() ?: return result.getOrThrow()
    if (failure !is LoginRequired) fail("$what (${Failure.of(failure).message})")
    return null
}

/** A value of a screen: what it has, whether a request runs and why the last one failed. */
internal class Section<T> {
    var value by mutableStateOf<T?>(null)
    var loading by mutableStateOf(false)
        private set
    var failure by mutableStateOf<Failure?>(null)
        private set
    // Screens key their LaunchedEffect on it; reload() asks for the value again.
    var version by mutableIntStateOf(0)
        private set
    private var request = 0

    val failed get() = failure != null

    // The value stays when a request fails, so a refresh never blanks a screen.
    suspend fun load(expired: () -> Unit, block: suspend () -> T): Boolean {
        val token = ++request
        loading = true
        failure = null
        try {
            val result = guarded(expired, block)
            if (token != request) return false
            result.onSuccess { value = it }.onFailure { if (it !is LoginRequired) failure = Failure.of(it) }
            return result.isSuccess
        } finally {
            if (token == request) loading = false
        }
    }

    fun reload(clear: Boolean = false) {
        if (clear) value = null
        failure = null
        version++
    }
}

/**
 * Pages behind a cursor: the first page, the next ones near the end of a list and their merge.
 * A failed continuation waits for [retryMore] instead of asking again on every scroll.
 */
internal class Pager<C : Any, P : Any>(
    private val first: suspend () -> P,
    private val next: suspend (C) -> P,
    private val cursor: (P) -> C?,
    private val merge: (P, P) -> P
) {
    val section = Section<P>()
    val page get() = section.value
    var loadingMore by mutableStateOf(false)
        private set
    var moreFailure by mutableStateOf<Failure?>(null)
        private set

    val hasMore get() = page?.let(cursor) != null
    val canLoadMore get() = hasMore && !loadingMore && moreFailure == null && !section.loading

    suspend fun refresh(expired: () -> Unit): Boolean {
        moreFailure = null
        return section.load(expired, first)
    }

    suspend fun more(expired: () -> Unit) {
        val current = page ?: return
        val at = cursor(current) ?: return
        if (!canLoadMore) return
        loadingMore = true
        try {
            guarded(expired) { next(at) }
                .onSuccess { more -> section.value = merge(section.value ?: current, more) }
                .onFailure { if (it !is LoginRequired) moreFailure = Failure.of(it) }
        } finally {
            loadingMore = false
        }
    }

    fun retryMore() {
        moreFailure = null
    }

    fun update(transform: (P) -> P) {
        section.value = section.value?.let(transform)
    }

    fun reload() {
        moreFailure = null
        section.reload(clear = true)
    }
}
