package dev.stride.reader

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.google.gson.GsonBuilder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

// Explicit ordered broadcasts only. Reply directly to adb, without logcat or a running Activity.
class ProbeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!isOrderedBroadcast) return
        val reply = goAsync()
        // The broadcast can start the process without MainActivity.
        HttpTransport.configure(NetworkSettings(context).readConfig())
        probeAppContext = context.applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val json = withTimeout(40_000) {
                    val account = probeAccount
                    val refusals = account.expired.value
                    val data = probe(intent::getStringExtra)
                    // A state holder keeps the refusal to itself, as for a screen.
                    if (account.expired.value != refusals) throw LoginRequired()
                    GsonBuilder().serializeNulls().create().toJson(data)
                }
                if (json.length > 100_000) throw BadProbe("result_too_large")
                reply.resultData = json
                reply.resultCode = 1
            } catch (e: Exception) {
                val code = when (e) {
                    is BadProbe -> e.field
                    is LoginRequired -> "login_required"
                    is HttpFailure -> "http_${e.status}"
                    is TimeoutCancellationException -> "timeout"
                    is MarkupError -> "markup_${e.parser}"
                    else -> e.javaClass.simpleName
                }
                reply.resultData = """{"error":"$code"}"""
                reply.resultCode = -1
            } finally {
                reply.finish()
            }
        }
    }
}
