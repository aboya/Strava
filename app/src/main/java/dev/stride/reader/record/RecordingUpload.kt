package dev.stride.reader.record

import android.content.Context
import dev.stride.reader.upload.UploadFile

internal val FitFileRef.uploadKey get() = uri?.toString() ?: requireNotNull(file).absolutePath
internal fun FitFileRef.uploadFile(context: Context): UploadFile {
    val app = context.applicationContext
    return UploadFile(uploadKey, displayName, sizeBytes) { FitStorage.openStream(app, this) }
}
