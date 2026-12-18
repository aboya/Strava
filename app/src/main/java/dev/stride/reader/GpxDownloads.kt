package dev.stride.reader

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.Writer
import javax.xml.parsers.SAXParserFactory
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.helpers.DefaultHandler

private const val GPX_MIME = "application/gpx+xml"

internal fun gpxBaseName(title: String): String =
    title.replace(Regex("""[^\p{L}\p{N} _.-]"""), "_").take(80).trim(' ', '.').ifBlank { "Stride" }

// Preserve the original GPX, including elevation, waypoints and metadata. Reject HTML or partial downloads.
internal class RouteGpx(val xml: String) {
    var points = 0
        private set
    init {
        require("<!DOCTYPE" !in xml)
        val parser = SAXParserFactory.newInstance().apply { isNamespaceAware = true }.newSAXParser()
        parser.parse(InputSource(xml.reader()), object : DefaultHandler() {
            var root = true
            override fun startElement(uri: String, localName: String, qName: String, attributes: Attributes) {
                if (root) {
                    require(localName == "gpx")
                    root = false
                }
                if (localName == "trkpt" || localName == "rtept") {
                    require(attributes.getValue("lat").toDouble() in -90.0..90.0)
                    require(attributes.getValue("lon").toDouble() in -180.0..180.0)
                    points++
                }
            }
        })
        require(points >= 2)
    }
}

@Composable
internal fun rememberGpxExport(denied: (String) -> Unit, save: () -> Unit): () -> Unit {
    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) save() else denied("Для сохранения GPX разрешите запись в «Загрузки»")
    }
    return {
        val permission = android.Manifest.permission.WRITE_EXTERNAL_STORAGE
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
            ContextCompat.checkSelfPermission(context, permission) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            launcher.launch(permission)
        } else save()
    }
}

// The GPX action of a top bar. The track is built on tap, saved to Downloads and offered to other apps.
@Composable
internal fun GpxButton(title: String, failure: String, notify: (String) -> Unit, expired: () -> Unit,
                       enabled: Boolean = true, track: suspend () -> GpxTrack) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    val build by rememberUpdatedState(track)
    val export = rememberGpxExport({ busy = false; notify(it) }) {
        scope.launch {
            try {
                notify(context.saveAndOpenGpx(title, build()))
            } catch (e: CancellationException) {
                throw e
            } catch (_: LoginRequired) {
                expired()
            } catch (_: Exception) {
                notify(failure)
            } finally {
                busy = false
            }
        }
    }
    TextButton(onClick = {
        if (!busy) {
            busy = true
            export()
        }
    }, enabled = enabled && !busy) {
        if (busy) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp, color = Orange)
        else Text("GPX", color = Orange, fontWeight = FontWeight.Bold)
    }
}

internal suspend fun Context.downloadGpx(title: String, write: (Writer) -> Unit): Uri = withContext(Dispatchers.IO) {
    val name = gpxBaseName(title)
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
        @Suppress("DEPRECATION")
        val directory = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val file = writeLegacyDownload(directory, title, write)
        return@withContext FileProvider.getUriForFile(this@downloadGpx, "$packageName.gpx", file)
    }

    val values = ContentValues().apply {
        put(MediaStore.Downloads.DISPLAY_NAME, "$name.gpx")
        put(MediaStore.Downloads.MIME_TYPE, GPX_MIME)
        put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
        put(MediaStore.Downloads.IS_PENDING, 1)
    }
    val uri = checkNotNull(contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values))
    try {
        checkNotNull(contentResolver.openOutputStream(uri)).bufferedWriter().use(write)
        val publish = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
        check(contentResolver.update(uri, publish, null, null) == 1)
        uri
    } catch (e: Exception) {
        runCatching { contentResolver.delete(uri, null, null) }
        throw e
    }
}

internal fun writeLegacyDownload(directory: File, title: String, track: GpxTrack): File =
    writeLegacyDownload(directory, title) { writeGpx(it, title, track) }

internal fun writeLegacyDownload(directory: File, title: String, write: (Writer) -> Unit): File {
    check(directory.mkdirs() || directory.isDirectory)
    val name = gpxBaseName(title)
    var file = File(directory, "$name.gpx")
    var index = 1
    while (!file.createNewFile()) file = File(directory, "$name (${index++}).gpx")
    try {
        file.bufferedWriter().use(write)
        return file
    } catch (e: Exception) {
        file.delete()
        throw e
    }
}

internal suspend fun Context.saveAndOpenGpx(title: String, track: GpxTrack): String {
    val uri = try {
        downloadGpx(title) { writeGpx(it, title, track) }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        return "Не удалось сохранить GPX в «Загрузки»"
    }
    return try {
        openGpx(uri)
        "GPX сохранён в «Загрузки»"
    } catch (_: Exception) {
        "GPX сохранён в «Загрузки». Не удалось открыть файл"
    }
}

internal fun Context.openGpx(uri: Uri) {
    val view = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(uri, GPX_MIME)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    startActivity(Intent.createChooser(view, "Открыть GPX с помощью"))
}
