package dev.stride.reader

/**
 * The debug log of every module. The application sets [sink] in a debug build; a release and the unit tests
 * have none. Lines carry ids, counters and page structure, never cookies or tokens.
 */
object Debug {
    @Volatile var sink: ((String) -> Unit)? = null

    fun log(text: String) {
        sink?.invoke(text)
    }

    fun failure(error: Throwable) = when (error) {
        is LoginRequired -> "требуется вход"
        is HttpFailure -> "HTTP ${error.status}"
        else -> error.javaClass.simpleName + (error.message?.let { ": ${it.take(200)}" } ?: "")
    }
}
