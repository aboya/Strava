package dev.stride.reader

import java.util.ServiceLoader

/** Finds the texts shown to the user. The application answers from its string resources. */
interface TextSource {
    /** The string resource [id] of an Android module. */
    fun get(id: Int, args: Array<out Any?>): String
    fun get(key: ModelText, args: Array<out Any?>): String
}

/**
 * Where [localized] takes the texts from. The application class sets it before anything else runs. Unit tests set nothing:
 * the test fixtures of this module are found as a service and read the same strings.xml files.
 */
object Texts {
    @Volatile var source: TextSource? = null
    private val found by lazy { ServiceLoader.load(TextSource::class.java, TextSource::class.java.classLoader).firstOrNull() }

    internal val current get() = source ?: found ?: error("Texts.source is not set")
}

/** A string resource outside a composable. Composables use stringResource. */
fun localized(id: Int, vararg args: Any?): String = Texts.current.get(id, args)

fun localized(key: ModelText, vararg args: Any?): String = Texts.current.get(key, args)
