package dev.stride.reader

import android.app.Application
import android.util.Log
import dev.stride.reader.map.chosenTiles
import dev.stride.reader.map.mapPictures
import dev.stride.reader.record.TrackRecorder

// Runs before the activity, the recording service and the debug receiver.
class StrideApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Texts.source = ResourceTexts(this)
        TrackRecorder.map = mapPictures { chosenTiles(AccountStore(this, "mapy")) }
        if (BuildConfig.DEBUG) Debug.sink = { text -> text.chunked(3500).forEach { Log.i("StrideDebug", it) } }
    }
}
