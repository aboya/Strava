package dev.stride.reader

import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun ChallengesScreen(
    store: FeedStore,
    back: () -> Unit,
    expired: () -> Unit,
    openChallenge: (GalleryChallenge) -> Unit
) {
    var sport by retain("sport") { mutableStateOf(ChallengeSport.ALL) }
    var refresh by retain("refresh") { mutableIntStateOf(0) }
    var cards by retain("cards", sport, refresh) { mutableStateOf<List<GalleryChallenge>?>(null) }
    var failed by retain("failed", sport, refresh) { mutableStateOf<Failure?>(null) }
    var pending by retain("pending") { mutableStateOf<Long?>(null) }
    val snackbar = retain("snackbar") { SnackbarHostState() }
    val scope = screenScope()
    LoadOnce("cards.load", sport, refresh) {
        guarded(expired) {
            cards = ChallengeApi.challenges(sport)
        }.onFailure { failure ->
            if (failure !is LoginRequired) failed = Failure.of(failure)
        }
    }
    fun toggle(card: GalleryChallenge) {
        if (pending != null) return
        pending = card.id
        scope.launch {
            try {
                guarded(expired) {
                    ChallengeApi.toggle(card)
                    cards = cards?.map { if (it.id == card.id) it.copy(joined = !card.joined) else it }
                }.onFailure { failure ->
                    if (failure !is LoginRequired) {
                        scope.launch { snackbar.showSnackbar("Strava не подтвердила изменение. Обновите список (${Failure.of(failure).message})") }
                    }
                }
            } finally {
                pending = null
            }
        }
    }
    Scaffold(Modifier.fillMaxSize(), snackbarHost = { SnackbarHost(snackbar) }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                BackButton(back)
                Text("Challenges", Modifier.weight(1f), fontSize = 22.sp, fontWeight = FontWeight.Bold)
                IconButton({ refresh++ }, enabled = pending == null) { Icon(Icons.Default.Refresh, "Обновить") }
            }
            LazyRow(contentPadding = PaddingValues(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(ChallengeSport.entries) { choice ->
                    FilterChip(sport == choice, { sport = choice }, { Text(choice.label) },
                        enabled = pending == null, shape = CircleShape,
                        colors = FilterChipDefaults.filterChipColors(selectedContainerColor = Orange,
                            selectedLabelColor = Color.White))
                }
            }
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                val list = cards
                when {
                    failed != null -> RetryButton("Не удалось загрузить", failed) { refresh++ }
                    list == null -> CircularProgressIndicator(color = Orange)
                    list.isEmpty() -> Text("Нет доступных челленджей")
                    else -> key(sport) {
                        LazyVerticalGrid(GridCells.Adaptive(154.dp), Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            items(list, key = { it.id }) { card ->
                                ChallengeTile(card, pending, { openChallenge(card) }) { toggle(card) }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ChallengeTile(card: GalleryChallenge, pending: Long?, open: () -> Unit, toggle: () -> Unit) {
    val bitmap by produceState<ImageBitmap?>(null, card.image) {
        try {
            value = Images.trophyIcon(card.image)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // A missing badge must not hide the challenge.
        }
    }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Box(Modifier.size(78.dp).clickable(onClick = open), contentAlignment = Alignment.Center) {
                bitmap?.let { Image(it, null, Modifier.fillMaxSize()) }
                    ?: Icon(Icons.Default.Star, null, Modifier.fillMaxSize().padding(18.dp), tint = Orange)
            }
            Text(card.name, Modifier.fillMaxWidth(), textAlign = TextAlign.Center,
                fontWeight = FontWeight.Bold, fontSize = 15.sp, lineHeight = 18.sp)
            for (text in listOf(card.dates, card.goal, card.reward).filter { it.isNotBlank() }) {
                Text(text, textAlign = TextAlign.Center, fontSize = 12.sp, lineHeight = 16.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            val busy = pending == card.id
            Button(toggle, Modifier.fillMaxWidth(), enabled = pending == null, contentPadding = PaddingValues(6.dp),
                colors = ButtonDefaults.buttonColors(containerColor = if (card.joined) Color.Transparent else Orange,
                    contentColor = if (card.joined) Orange else Color.White),
                border = if (card.joined) androidx.compose.foundation.BorderStroke(1.dp, Orange) else null) {
                if (busy) CircularProgressIndicator(Modifier.size(18.dp), color = Orange, strokeWidth = 2.dp)
                else Text(if (card.joined) "Покинуть" else "Вступить")
            }
        }
    }
}
