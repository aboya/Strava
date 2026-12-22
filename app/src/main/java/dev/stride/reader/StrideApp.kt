package dev.stride.reader

import android.app.Application
import android.util.Log

// Runs before the activity, the recording service and the debug receiver.
class StrideApp : Application() {
    override fun onCreate() {
        super.onCreate()
        if (BuildConfig.DEBUG) Debug.sink = { text -> text.chunked(3500).forEach { Log.i("StrideDebug", it) } }
    }
}
