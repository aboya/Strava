package dev.stride.reader

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs

private fun weekTime(seconds: Long): String = when {
    seconds >= 3600 -> "${seconds / 3600} ч ${seconds / 60 % 60} мин"
    seconds >= 60 -> "${seconds / 60} мин ${seconds % 60} с"
    else -> "$seconds с"
}

// The reference displays completed hundredths of a kilometre, including in the comparison.
internal fun weekDistance(meters: Double) = String.format(Locale.ROOT, "%.2f км", (meters / 10).toLong() / 100.0)
private val shortDate = DateTimeFormatter.ofPattern("dd.MM")

@Composable
internal fun WeeklyCard(tab: FeedTab, reload: () -> Unit) {
    var now by remember { mutableStateOf(ZonedDateTime.now()) }
    val history = tab.week
    LaunchedEffect(history) {
        while (true) {
            now = ZonedDateTime.now()
            delay(60_000)
        }
    }
    val window = WeekWindow(now)
    LaunchedEffect(window.monday, now.zone) {
        if (history != null && !history.covers(window) && !tab.refreshing) reload()
    }
    val data = history?.takeIf { it.covers(window) }
    val sports = tab.weekSports
    val current = data?.let { window.totals(it.rows, sports) }
    val delta = current?.minus(window.totals(data.rows, sports, last = true))
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().background(colors.surface).padding(horizontal = 16.dp, vertical = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Моя неделя", fontWeight = FontWeight.Bold, fontSize = 19.sp, lineHeight = 23.sp)
                Text("${shortDate.format(window.monday)} — ${shortDate.format(now)}", fontSize = 12.sp,
                    lineHeight = 16.sp, color = colors.onSurfaceVariant)
            }
            WeekSport.entries.forEach { sport ->
                val selected = sport in sports
                IconToggleButton(selected, onCheckedChange = {
                    tab.weekSports = if (it) sports + sport else sports - sport
                }) {
                    Box(Modifier.size(36.dp).background(if (selected) Orange else colors.surfaceVariant, CircleShape),
                        contentAlignment = Alignment.Center) {
                        Icon(painterResource(sport.icon), sport.label, Modifier.size(22.dp),
                            tint = if (selected) Color.White else colors.onSurfaceVariant)
                    }
                }
            }
        }
        Spacer(Modifier.height(12.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            @Composable fun RowScope.stat(weight: Float, label: String, value: String?, change: Long?, format: (Long) -> String) {
                Column(Modifier.weight(weight)) {
                    Text(label, fontSize = 13.sp, lineHeight = 18.sp, color = colors.onSurfaceVariant)
                    Text(value ?: "—", fontSize = 18.sp, lineHeight = 25.sp, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(4.dp))
                    val diff = when {
                        change == null -> "—"
                        change == 0L -> "= " + format(0)
                        change > 0 -> "▲ " + format(change)
                        else -> "▼ " + format(abs(change))
                    }
                    Text(diff, Modifier.background(colors.surfaceVariant, RoundedCornerShape(4.dp))
                        .padding(horizontal = 5.dp, vertical = 2.dp), color = colors.onSurfaceVariant,
                        fontSize = 12.sp, lineHeight = 16.sp)
                }
            }
            stat(.95f, "Тренировки", current?.count?.toString(), delta?.count?.toLong()) { it.toString() }
            stat(1.16f, "В движении", current?.let { weekTime(it.seconds) }, delta?.seconds, ::weekTime)
            stat(1.1f, "Дистанция", current?.let { weekDistance(it.meters) }, delta?.meters?.div(10)?.toLong()) {
                weekDistance(it * 10.0)
            }
        }
        if (tab.weekFailed) {
            TextButton(onClick = reload) { Text("Не удалось обновить неделю. Повторить") }
        } else {
            Text("По сравнению с тем же периодом прошлой недели", Modifier.padding(top = 10.dp),
                color = colors.onSurfaceVariant, fontSize = 11.sp, lineHeight = 15.sp)
        }
    }
}
