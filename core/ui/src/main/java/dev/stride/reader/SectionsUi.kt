package dev.stride.reader

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.stride.reader.ui.R

// "Не удалось … (причина). Повторить" with the reason of the last failure.
@Composable
fun RetryButton(text: String, failure: Failure?, modifier: Modifier = Modifier, retry: () -> Unit) {
    TextButton(retry, modifier) {
        Text(text + (failure?.message?.let { " ($it)" }.orEmpty()) + stringResource(R.string.ui_retry_suffix), textAlign = TextAlign.Center)
    }
}

// Calls load when the list shows one of its last items. A Pager decides whether there is more.
@Composable
fun NearEnd(list: LazyListState, enabled: Boolean, margin: Int = 3, load: suspend () -> Unit) {
    val near by remember(list) {
        derivedStateOf {
            val info = list.layoutInfo
            val last = info.visibleItemsInfo.lastOrNull()?.index ?: 0
            info.totalItemsCount > 0 && last >= info.totalItemsCount - margin
        }
    }
    LaunchedEffect(near, enabled) { if (near && enabled) load() }
}

// The last item of a paged list: a spinner while more pages come, a retry after a failed page,
// and the number of entries the parser could not read.
@Composable
fun PagerEnd(pager: Pager<*, *>, skipped: List<MarkupIssue> = emptyList()) {
    Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
        val failure = pager.moreFailure
        when {
            failure != null -> RetryButton(stringResource(R.string.ui_more_failed), failure, retry = pager::retryMore)
            pager.loadingMore || pager.hasMore ->
                CircularProgressIndicator(Modifier.size(24.dp), color = Orange, strokeWidth = 2.dp)
            skipped.isNotEmpty() -> Text(skippedNote(skipped).trim(), fontSize = 13.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
        }
    }
}

// Entries the parser could not read are not silently missing from the feed.
fun skippedNote(skipped: List<MarkupIssue>) =
    if (skipped.isEmpty()) "" else localized(R.string.ui_rows_skipped, skipped.size)
