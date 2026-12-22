package dev.stride.reader.library

import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.stride.reader.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import org.jsoup.Jsoup
import java.util.Locale

internal class RoutePager(private val filter: RouteFilter, private val routes: RouteApi) {
    private val seen = mutableSetOf<String>()
    private val ids = mutableSetOf<String>()
    private var cursor: String? = "0"
    val more get() = cursor != null

    suspend fun next(): List<SavedRoute> {
        val after = requireNotNull(cursor)
        val page = routes.saved(filter, after)
        check(page.next == null || page.next != after && page.next !in seen)
        seen += after
        cursor = page.next
        return page.rows.filter { ids.add(it.id) }
    }
}
