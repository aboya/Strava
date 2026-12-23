package dev.stride.reader.workout

import android.view.LayoutInflater
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.media3.common.AudioAttributes
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import dev.stride.reader.*
import dev.stride.reader.R

private class Playback {
    var position = 0L
    var play = true
}

@Composable
internal fun VideoPage(photo: Photo, active: Boolean) {
    val url = photo.videoUrl
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    val playback = remember(url) { Playback() }
    var failed by remember(url) { mutableStateOf(false) }
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        if (active && lifecycle == Lifecycle.State.RESUMED && url != null && !failed) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { context ->
                    val view = LayoutInflater.from(context).inflate(R.layout.video_player, null) as PlayerView
                    val player = ExoPlayer.Builder(context).build()
                    // Attaching an idle player otherwise shows the paused controls over the first frames.
                    view.controllerAutoShow = !playback.play
                    view.player = player
                    player.setAudioAttributes(AudioAttributes.DEFAULT, true)
                    player.setHandleAudioBecomingNoisy(true)
                    player.addListener(object : Player.Listener {
                        override fun onPlayerError(error: PlaybackException) { failed = true }
                        override fun onIsPlayingChanged(isPlaying: Boolean) {
                            view.keepScreenOn = isPlaying
                            if (isPlaying) {
                                view.controllerAutoShow = true
                                view.hideController()
                            }
                        }
                    })
                    player.setMediaItem(MediaItem.fromUri(url), playback.position)
                    player.playWhenReady = playback.play
                    player.prepare()
                    view
                },
                onReset = null,
                onRelease = { view ->
                    val player = view.player ?: return@AndroidView
                    playback.position = player.currentPosition
                    playback.play = player.playWhenReady
                    view.player = null
                    player.release()
                }
            )
        } else {
            remotePhoto(photo.url, 1024)?.let {
                Image(it, stringResource(R.string.video_frame), Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
            }
            if (url == null || failed) {
                Column(Modifier.background(Color.Black.copy(alpha = .8f)).padding(16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(if (url == null) stringResource(R.string.video_unavailable) else stringResource(R.string.video_play_failed))
                    if (failed) TextButton(onClick = { playback.play = true; failed = false }) {
                        Text(stringResource(R.string.retry), color = Orange)
                    }
                }
            }
        }
    }
}
