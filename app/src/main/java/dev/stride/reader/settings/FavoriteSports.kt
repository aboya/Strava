package dev.stride.reader.settings

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.stride.reader.*
import dev.stride.reader.R

/** The sports offered in the lists of the application, by their codes. None chosen means all of them. */
internal class FavoriteSports(initial: Set<String>, private val store: (Set<String>) -> Unit) {
    var codes by mutableStateOf(initial)
        private set

    fun save(next: Set<String>) {
        store(next)
        codes = next
    }

    // [keep] is what is chosen now: a list never hides its own value. A list without any favourite stays whole.
    fun of(options: List<String>, vararg keep: String?): List<String> =
        if (options.none(codes::contains)) options else options.filter { it in codes || it in keep }

    companion object {
        private const val KEY = "codes"

        fun read(context: Context): FavoriteSports {
            val prefs = context.getSharedPreferences("favorite_sports", Context.MODE_PRIVATE)
            return FavoriteSports(prefs.getStringSet(KEY, null).orEmpty().toSet()) { prefs.edit().putStringSet(KEY, it).apply() }
        }
    }
}

// A long list stays near its button and scrolls inside instead of covering the screen.
@Composable
internal fun listMenuHeight(): Dp = minOf(320.dp, LocalConfiguration.current.screenHeightDp.dp * .5f)

@Composable
internal fun FavoriteSportsField(options: Map<String, String>, chosen: Set<String>, enabled: Boolean, change: (Set<String>) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    // A code saved from a longer list of the website stays visible and can be cleared.
    val all = options + (chosen - options.keys).associateWith { Sport.label(it) }
    Box(Modifier.padding(vertical = 6.dp)) {
        Row(Modifier.fillMaxWidth().heightIn(min = 40.dp).clip(RoundedCornerShape(18.dp))
            .background(colors.onSurface.copy(alpha = .07f))
            .clickable(enabled = enabled, role = Role.DropdownList) { expanded = true }
            .padding(start = 14.dp, end = 8.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(if (chosen.isEmpty()) stringResource(R.string.all_sports) else all.filterKeys(chosen::contains).values.joinToString(),
                Modifier.weight(1f), fontSize = 14.sp, lineHeight = 18.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Icon(Icons.Default.ArrowDropDown, null, Modifier.size(20.dp), tint = colors.onSurfaceVariant)
        }
        DropdownMenu(expanded, { expanded = false }, Modifier.heightIn(max = listMenuHeight())) {
            all.forEach { (code, label) ->
                val checked = code in chosen
                DropdownMenuItem(text = { Text(label) }, leadingIcon = {
                    Checkbox(checked, onCheckedChange = null, colors = CheckboxDefaults.colors(checkedColor = Orange))
                }, onClick = { change(if (checked) chosen - code else chosen + code) })
            }
        }
    }
}
