package dev.stride.reader

import android.os.Bundle
import android.view.View
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.Image
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.lifecycleScope
import dev.stride.reader.record.TrackRecorder
import dev.stride.reader.settings.AccountSettings
import dev.stride.reader.settings.SettingsButton
import kotlinx.coroutines.launch

private val LightColors = lightColorScheme(
    primary = Color(0xFFC43800), onPrimary = Color.White,
    secondary = Color(0xFF494950), secondaryContainer = Color(0xFFFFE6D9),
    surface = Color.White, onSurface = Color(0xFF18181D),
    surfaceVariant = Color(0xFFF2F2F4), onSurfaceVariant = Color(0xFF606068),
    outline = Color(0xFF85858D), outlineVariant = Color(0xFFE6E6E9),
    surfaceTint = Color.Transparent
)
private val DarkColors = darkColorScheme(
    primary = Color(0xFFFF8656), onPrimary = Color.Black,
    secondary = Color(0xFFDDDDDF), secondaryContainer = Color(0xFF552C1F),
    surface = Color(0xFF1E1E22), onSurface = Color(0xFFF9F9FA),
    surfaceVariant = Color(0xFF101012), onSurfaceVariant = Color(0xFFBCBCC3),
    outline = Color(0xFF94949C), outlineVariant = Color(0xFF38383F),
    surfaceTint = Color.Transparent
)

class MainActivity : ComponentActivity() {
    private val model by viewModels<SessionModel>()
    private val session get() = model.session
    private var debug: android.content.BroadcastReceiver? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (BuildConfig.DEBUG) Debug.log("navigation created restoredBundle=${savedInstanceState != null}")
        session.attach(this)
        session.startup()
        lifecycleScope.launch { TrackRecorder.recover(this@MainActivity) }
        debug = if (BuildConfig.DEBUG) DebugCommands.register(this) { session.screen } else null
        setContent {
            MaterialTheme(colorScheme = if (isSystemInDarkTheme()) DarkColors else LightColors) {
                Surface(Modifier.fillMaxSize()) { Stride(session, window) }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (BuildConfig.DEBUG) Debug.log("navigation saved layers=${session.timeline.nav.layers.size}")
    }

    override fun onDestroy() {
        debug?.let(::unregisterReceiver)
        session.detach(this)
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        session.resume()
    }

    override fun onStop() {
        AppGraph.of(this).cookies.flush()
        super.onStop()
    }
}

@Composable
private fun Stride(session: Session, window: android.view.Window) {
    var settings by remember(session.screen) { mutableStateOf(false) }
    // The journal and the calendar are darker than their tiles, up to the edges of the screen.
    val nav = session.timeline.nav
    val journal = session.screen in listOf(Screen.FEED, Screen.HOME) && !settings && !nav.pinned &&
        (nav.tab == Tab.TRAINING || nav.tab == Tab.CALENDAR)
    Box(Modifier.fillMaxSize().then(if (journal) Modifier.background(MaterialTheme.colorScheme.surfaceVariant) else Modifier)
        .safeDrawingPadding().imePadding()) {
        // Keep the feed, its scroll position and any open browser alive under settings.
        Box(if (settings) Modifier.clearAndSetSemantics {} else Modifier) {
            StrideContent(session) { settings = true }
        }
        if (settings) AccountSettings(session, window) { settings = false }
    }
}

@Composable
private fun StrideContent(session: Session, settings: () -> Unit) {
    val page = session.screen
    val inBrowser = page == Screen.LOGIN || page == Screen.WEB
    BackHandler(enabled = page !in listOf(Screen.FEED, Screen.HOME, Screen.SIGN_OUT, Screen.AUTH)) { session.back() }
    Column(Modifier.fillMaxSize()) {
        if (inBrowser) {
            Row(Modifier.fillMaxWidth().heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
                BackButton(session::back)
                Column(Modifier.weight(1f)) {
                    Text(if (page == Screen.LOGIN) stringResource(R.string.sign_in_title) else "Strava",
                        fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text("strava.com", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
                }
                if (page == Screen.LOGIN) SettingsButton(settings)
            }
            if (page == Screen.LOGIN && session.hasPassword) {
                TextButton(onClick = session::useSavedPassword, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.use_saved_password))
                }
            }
            if (session.loading) LinearProgressIndicator(Modifier.fillMaxWidth(), color = Orange)
            else HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        }
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            if (inBrowser) {
                AndroidView(
                    factory = { session.createBrowser() },
                    modifier = Modifier.fillMaxSize(),
                    onReset = null,
                    onRelease = session::release,
                    update = { it.visibility = if (inBrowser) View.VISIBLE else View.INVISIBLE }
                )
            }
            when (page) {
                Screen.HOME, Screen.ERROR -> Welcome(session, settings)
                Screen.FEED, Screen.SAMPLE -> Timeline(session, settings)
                Screen.SIGN_OUT, Screen.CHECK, Screen.AUTH -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    CircularProgressIndicator(color = Orange, strokeWidth = 3.dp)
                    Spacer(Modifier.height(18.dp))
                    Text(when (page) {
                        Screen.AUTH -> stringResource(R.string.signing_in)
                        Screen.CHECK -> stringResource(R.string.loading_feed)
                        else -> stringResource(R.string.ending_session)
                    })
                }
                else -> Unit
            }
        }
    }
}

@Composable
private fun Welcome(session: Session, settings: () -> Unit) {
    val failed = session.screen == Screen.ERROR
    Column(Modifier.widthIn(max = 680.dp).fillMaxSize()) {
        Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(start = 18.dp, end = 6.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text("STRIDE", fontSize = 24.sp, fontWeight = FontWeight.Black, fontStyle = FontStyle.Italic,
                color = Orange, letterSpacing = (-1).sp, modifier = Modifier.weight(1f))
            SettingsButton(settings)
        }
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val heroHeight = minOf(maxWidth * 1.12f, maxHeight - 282.dp)
            val showTrail = heroHeight >= maxWidth * .6f
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally) {
                if (showTrail) {
                    Image(painterResource(R.drawable.trail), null,
                        Modifier.fillMaxWidth().height(heroHeight), contentScale = ContentScale.Crop)
                }
                Column(Modifier.widthIn(max = 480.dp).padding(horizontal = 24.dp, vertical = 24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(if (failed) stringResource(R.string.no_connection) else stringResource(R.string.feed_title),
                        fontSize = 29.sp, lineHeight = 34.sp, textAlign = TextAlign.Center,
                        fontWeight = FontWeight.ExtraBold, letterSpacing = (-0.8).sp)
                    Spacer(Modifier.height(10.dp))
                    Text(session.message.ifBlank { stringResource(R.string.sign_in_intro) },
                        color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center,
                        fontSize = 16.sp, lineHeight = 22.sp)
                    Spacer(Modifier.height(24.dp))
                    Button(
                        onClick = { if (failed) session.retry() else session.login() },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = Orange, contentColor = Color.White),
                        shape = ButtonShape
                    ) {
                        Text(if (failed) stringResource(R.string.retry) else stringResource(R.string.sign_in), fontSize = 17.sp,
                            fontWeight = FontWeight.Bold)
                    }
                    Spacer(Modifier.height(8.dp))
                    OutlinedButton(onClick = session::sample, shape = ButtonShape,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp)) {
                        Text(stringResource(R.string.sample_feed), fontSize = 16.sp, fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface)
                    }
                }
            }
        }
    }
}
