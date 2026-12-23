package dev.stride.reader.workout

import androidx.compose.foundation.Image
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.stride.reader.*
import dev.stride.reader.R
import kotlinx.coroutines.CancellationException

@Composable
internal fun WorkoutMap(item: Workout, demo: Boolean, modifier: Modifier = Modifier) {
    val cfg = LocalConfiguration.current
    val maxHeight = mediaMaxHeight(cfg.screenHeightDp.dp, cfg.screenWidthDp.dp)
    @Composable
    fun MapBody(content: @Composable (Modifier) -> Unit) {
        if (maxHeight == androidx.compose.ui.unit.Dp.Unspecified) {
            content(modifier.fillMaxWidth().aspectRatio(400f / 210f))
        } else {
            BoxWithConstraints(modifier.fillMaxWidth()) {
                content(Modifier.fillMaxWidth().height(minOf(maxWidth * (210f / 400f), maxHeight)))
            }
        }
    }
    if (demo) {
        if (item.mine) MapBody { size -> Image(painterResource(dev.stride.reader.ui.R.drawable.sample_route), stringResource(R.string.sample_route), size, contentScale = ContentScale.Crop) }
        return
    }
    val url = (if (isSystemInDarkTheme()) item.darkMapUrl else null) ?: item.mapUrl ?: return
    var image by remember(url) { mutableStateOf(Images.cachedMap(url)) }
    LaunchedEffect(url) {
        if (image != null) return@LaunchedEffect
        try {
            image = Images.map(url)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // A missing preview must not prevent reading the activity.
        }
    }
    image?.let { bmp -> MapBody { size -> Image(bmp, stringResource(R.string.route), size, contentScale = ContentScale.Crop) } }
}
