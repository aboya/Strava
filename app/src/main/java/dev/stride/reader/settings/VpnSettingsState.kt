package dev.stride.reader.settings

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.vpncore.catalog.VpnField
import com.vpncore.catalog.VpnKind
import com.vpncore.catalog.VpnSettings
import dev.stride.reader.*
import dev.stride.reader.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** The VPN form without Compose UI. The kinds, their fields and what is missing come from the catalog of NativeVpn. */
internal class VpnSettingsState(private val scope: CoroutineScope, private val api: VpnRequests) {
    val kinds: List<VpnKind> get() = VpnKinds.all
    var enabled by mutableStateOf(false)
        private set
    var kind by mutableStateOf(kinds.first())
        private set
    // Typed values of every kind: trying another one does not lose them.
    private var forms by mutableStateOf<Map<String, VpnSettings>>(emptyMap())
    var busy by mutableStateOf(true)
        private set
    var message by mutableStateOf("")
        private set
    var failed by mutableStateOf(false)
        private set

    val settings: VpnSettings get() = kind.settings(forms[kind.id] ?: VpnSettings())
    val fields: List<VpnField> get() = settings.let { values -> kind.fields.filter { it.isVisible(values) } }

    /** Why these settings cannot connect yet, or null. */
    val problem: String? get() {
        val values = settings
        val number = fields.filterIsInstance<VpnField.Number>().firstOrNull { !fits(it, values[it.key]) }
        return if (number != null) localized(R.string.vpn_number_range, number.label, number.min.toString(), number.max.toString())
        else kind.missing(values)
    }

    fun fits(field: VpnField.Number, text: String) = text.trim().toIntOrNull()?.let { it in field.min..field.max } == true

    suspend fun load() {
        guarded { api.form() }.onSuccess {
            enabled = it.enabled
            forms = it.settings
            it.kind?.let { saved -> kind = saved }
        }.onFailure { say(localized(R.string.phone_data_failed), error = true) }
        busy = false
    }

    fun enable(on: Boolean) {
        enabled = on
        say("")
    }

    fun choose(id: String) {
        kind = VpnKinds.find(id) ?: return
        say("")
    }

    fun edit(field: VpnField, value: String) = put(settings.with(field.key, value))

    /** Turns one option of a multiple choice on or off. */
    fun toggle(field: VpnField.Choice, value: String) {
        val now = settings.list(field.key)
        edit(field, field.options.map { it.value }.filter { (it in now) != (it == value) }.joinToString(","))
    }

    /** A picked file is kept only if it is one of this kind. */
    fun pick(field: VpnField.File, name: String, text: String) {
        try {
            field.accept(text)
            put(settings.with(field.key, text).with(field.nameKey, name))
        } catch (e: Exception) {
            say(e.message ?: localized(R.string.vpn_file_unreadable), error = true)
        }
    }

    fun unreadable() = say(localized(R.string.vpn_file_unreadable), error = true)

    fun check() {
        if (busy || refuse()) return
        run(localized(R.string.vpn_checking)) {
            guarded { api.check(kind, settings) }
                .onSuccess { say(localized(R.string.vpn_works)) }
                .onFailure { say(localized(R.string.vpn_failed, reason(it)), error = true) }
        }
    }

    /** Settings that are switched off may be incomplete. */
    fun save(done: (Boolean) -> Unit) {
        if (busy || enabled && refuse()) return
        run("") {
            guarded { api.save(enabled, kind, settings) }
                .onSuccess { done(enabled) }
                .onFailure { say(localized(R.string.phone_data_failed), error = true) }
        }
    }

    private fun run(text: String, block: suspend () -> Unit) {
        busy = true
        say(text)
        scope.launch {
            try {
                block()
            } finally {
                busy = false
            }
        }
    }

    private fun refuse(): Boolean = problem?.let { say(it, error = true); true } ?: false

    private fun put(values: VpnSettings) {
        forms = forms + (kind.id to values)
        say("")
    }

    private fun say(text: String, error: Boolean = false) {
        message = text
        failed = error
    }

    private fun reason(e: Throwable) = e.message?.removePrefix("VPN: ")?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
}
