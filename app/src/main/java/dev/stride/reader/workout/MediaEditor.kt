package dev.stride.reader.workout

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.stride.reader.*
import dev.stride.reader.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun MediaEditor(entries: List<EditMedia>, enabled: Boolean, busy: (Boolean) -> Unit,
                         update: (List<EditMedia>) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var error by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia()) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        busy(true)
        error = false
        scope.launch {
            try {
                val additions = uris.distinct().filter { uri -> entries.none { it.local == uri.toString() } }.mapNotNull {
                    try {
                        context.pickedMedia(it)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        error = true
                        null
                    }
                }
                update(entries + additions)
            } finally {
                busy(false)
            }
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.photo_and_video), Modifier.weight(1f), fontWeight = FontWeight.Bold)
            TextButton({
                picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
            }, enabled = enabled) {
                Icon(Icons.Default.Add, null, Modifier.size(18.dp))
                Text(stringResource(R.string.add))
            }
        }
        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            itemsIndexed(entries, key = { _, entry -> entry.id }) { index, entry ->
                val image = if (entry.local == null) entry.preview?.let { remotePhoto(it, 256) } else {
                    val bitmap by produceState<ImageBitmap?>(null, entry.local) {
                        try {
                            value = context.localPreview(entry)?.asImageBitmap()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            // The full file is checked on save.
                        }
                    }
                    bitmap
                }
                Box(Modifier.size(92.dp).clip(RoundedCornerShape(12.dp)).background(Color(0xFF282828)),
                    contentAlignment = Alignment.Center) {
                    if (image != null) Image(image, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                    else Text(if (entry.type == 2) stringResource(R.string.video) else stringResource(R.string.photo), color = Color.White, fontSize = 12.sp)
                    if (entry.type == 2 && image != null) Icon(Icons.Default.PlayArrow, stringResource(R.string.video),
                        Modifier.size(30.dp).background(Color.Black.copy(alpha = .55f), CircleShape), tint = Color.White)
                    IconButton({ update(entries.filterNot { it.id == entry.id }) },
                        Modifier.align(Alignment.TopEnd).size(38.dp), enabled = enabled) {
                        Icon(Icons.Default.Close, stringResource(R.string.delete_attachment, index + 1),
                            Modifier.size(25.dp).background(Color.Black.copy(alpha = .7f), CircleShape).padding(4.dp),
                            tint = Color.White)
                    }
                }
            }
        }
        if (entries.any { it.trim }) Text(stringResource(R.string.video_trim_note), fontSize = 13.sp)
        if (error) Text(stringResource(R.string.files_unreadable), color = MaterialTheme.colorScheme.error)
    }
}
