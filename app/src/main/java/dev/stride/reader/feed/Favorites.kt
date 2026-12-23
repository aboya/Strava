package dev.stride.reader.feed

import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.stride.reader.*
import dev.stride.reader.R

internal class Favorites(initial: Set<String>, val ownerId: String?, private val save: (Set<String>) -> Unit) {
    // Older versions allowed marking your own profile.
    var ids by mutableStateOf(initial.filterNot { it == ownerId }.toSet())
        private set

    fun toggle(id: String) {
        if (id == ownerId) return
        ids = if (id in ids) ids - id else ids + id
        save(ids)
    }
}

internal val LocalFavorites = staticCompositionLocalOf<Favorites> { error("Missing favorites") }

@Composable
internal fun rememberFavorites(store: FeedStore): Favorites {
    val context = LocalContext.current
    val owner = store.ownerId ?: store[FeedType.MINE].feed?.workouts?.firstNotNullOfOrNull { it.athleteId }
    return remember(store, owner) {
        val prefs = context.getSharedPreferences("favorites", Context.MODE_PRIVATE)
        val key = if (store.offline) "sample" else owner ?: "local"
        Favorites(prefs.getStringSet(key, emptySet()).orEmpty(), owner) {
            prefs.edit().putStringSet(key, it).apply()
        }
    }
}

internal fun Feed.filteredWorkouts(query: String, favorites: Set<String>?): List<Workout> {
    val term = query.trim()
    return workouts.filter { workout ->
        val included = favorites == null || !workout.mine && workout.athleteId in favorites
        included && (term.isEmpty() || workout.author.contains(term, true) ||
            workout.title.contains(term, true) || workout.sport.contains(term, true))
    }
}

@Composable
internal fun FavoriteStar(profileId: String, name: String, modifier: Modifier = Modifier.size(34.dp, 40.dp)) {
    val favorites = LocalFavorites.current
    if (profileId == favorites.ownerId) return
    val selected = profileId in favorites.ids
    Box(
        modifier
            .clip(CircleShape)
            .toggleable(selected, role = Role.Checkbox) { favorites.toggle(profileId) },
        contentAlignment = Alignment.Center
    ) {
        Icon(
            Icons.Default.Star,
            if (selected) stringResource(R.string.favorite_remove, name) else stringResource(R.string.favorite_add, name),
            Modifier.size(22.dp),
            if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
internal fun AthleteName(
    name: String, fontSize: TextUnit, modifier: Modifier = Modifier,
    weight: FontWeight = FontWeight.Normal, maxLines: Int = 1, profileId: String? = null
) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        Text(name, Modifier.weight(1f, fill = false), fontSize = fontSize,
            lineHeight = (fontSize.value + 4).sp, fontWeight = weight, maxLines = maxLines, overflow = TextOverflow.Ellipsis)
        if (profileId != null) FavoriteStar(profileId, name, Modifier.padding(start = 4.dp).size(32.dp))
    }
}
