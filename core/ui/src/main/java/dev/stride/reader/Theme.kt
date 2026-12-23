package dev.stride.reader

import android.content.res.Configuration
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.stride.reader.ui.R

val Orange = Color(0xFFFC4C02)
val ButtonShape = RoundedCornerShape(8.dp)

val WorkoutColors = darkColorScheme(surface = Color(0xFF141412), onSurface = Color.White,
    onSurfaceVariant = Color(0xFFE0E0DF), outlineVariant = Color(0xFF333332),
    primary = Orange, secondaryContainer = Color(0xFF422718))

fun isCompactLandscape(width: Dp, height: Dp): Boolean = width > height && width >= 600.dp && height < 520.dp

fun isCompactLandscape(config: Configuration): Boolean =
    isCompactLandscape(config.screenWidthDp.dp, config.screenHeightDp.dp)

@Composable
fun BackButton(back: () -> Unit) {
    IconButton(onClick = back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.ui_back)) }
}

// Overlays use the dark palette of the workout screen.
@Composable
fun Overlay(content: @Composable ColumnScope.() -> Unit) {
    MaterialTheme(colorScheme = WorkoutColors) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally, content = content)
        }
    }
}

@Composable
fun TopBar(title: String, back: () -> Unit, actions: @Composable RowScope.() -> Unit = {}) {
    val landscape = isCompactLandscape(LocalConfiguration.current)
    Row(
        Modifier.widthIn(max = if (landscape) 860.dp else 680.dp).fillMaxWidth().heightIn(min = if (landscape) 48.dp else 56.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        BackButton(back)
        Text(title, Modifier.weight(1f).padding(start = 12.dp), fontSize = 22.sp, fontWeight = FontWeight.Bold,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        actions()
    }
}
