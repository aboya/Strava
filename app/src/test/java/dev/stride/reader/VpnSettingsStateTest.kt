package dev.stride.reader

import com.vpncore.catalog.VpnCatalog
import com.vpncore.catalog.VpnField
import com.vpncore.catalog.VpnKind
import com.vpncore.catalog.VpnSettings
import dev.stride.reader.settings.VpnSettingsState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class VpnSettingsStateTest {
    private class Api(private val form: VpnForm = VpnForm(false, null, emptyMap()), private val refusal: String? = null) : VpnRequests {
        var saved: Triple<Boolean, VpnKind, VpnSettings>? = null
        var checks = 0
        override suspend fun form() = form
        override suspend fun save(enabled: Boolean, kind: VpnKind, settings: VpnSettings) { saved = Triple(enabled, kind, settings) }
        override suspend fun check(kind: VpnKind, settings: VpnSettings) {
            checks++
            refusal?.let { throw IOException("VPN: $it") }
        }
    }

    private val link = "vless://11111111-1111-1111-1111-111111111111@192.0.2.1:443?type=tcp&security=tls"

    private fun state(api: Api) = VpnSettingsState(CoroutineScope(Dispatchers.Unconfined), api).also { runBlocking { it.load() } }
    private fun VpnSettingsState.field(key: String) = kind.fields.first { it.key == key }

    @Test fun everyOfferedKindCanBeChosen() {
        val state = state(Api())
        state.kinds.forEach {
            state.choose(it.id)
            assertEquals(it.id, state.kind.id)
            assertTrue(it.id, state.fields.isNotEmpty())
        }
    }

    @Test fun onlyPublicListsAreLeftOut() {
        val hidden = VpnCatalog.kinds.map { it.id } - VpnKinds.all.map { it.id }.toSet()
        assertEquals(setOf("vpnobratno", "fastnode-ru-hy2", "vless-sub"), hidden.toSet())
        val state = state(Api())
        val before = state.kind.id
        state.choose("vpnobratno")
        assertEquals(before, state.kind.id)
    }

    @Test fun incompleteSettingsAreNotSwitchedOn() {
        val api = Api()
        val state = state(api)
        state.choose("vless")
        state.enable(true)
        var closed = false
        state.save { closed = true }
        assertFalse(closed)
        assertTrue(state.failed)
        assertNull(api.saved)
        state.edit(state.field("link"), link)
        state.save { closed = true }
        assertTrue(closed)
        assertEquals("vless", api.saved?.second?.id)
        assertEquals(link, api.saved?.third?.get("link"))
    }

    @Test fun switchedOffSettingsMayBeIncomplete() {
        val api = Api()
        val state = state(api)
        state.save {}
        assertEquals(false, api.saved?.first)
    }

    @Test fun typedValuesSurviveAnotherKind() {
        val state = state(Api())
        state.choose("vless")
        state.edit(state.field("link"), link)
        state.choose("sstp")
        state.choose("vless")
        assertEquals(link, state.settings["link"])
    }

    @Test fun numberOutOfRangeIsAProblem() {
        val state = state(Api())
        state.choose("warp")
        assertNull(state.problem)
        state.edit(state.field("pool"), "0")
        assertNotNull(state.problem)
        state.edit(state.field("pool"), "")
        assertNotNull(state.problem)
    }

    @Test fun aWrongFileIsRefusedAndTheOldOneStays() {
        val state = state(Api())
        state.choose("openvpn")
        state.pick(state.field("profile") as VpnField.File, "photo.jpg", "nonsense")
        assertTrue(state.failed)
        assertEquals("", state.settings["profile"])
    }

    @Test fun checkTellsTheReason() {
        val api = Api(refusal = "timeout")
        val state = state(api)
        state.choose("vless")
        state.check()
        assertEquals(0, api.checks)
        state.edit(state.field("link"), link)
        state.check()
        assertEquals(1, api.checks)
        assertTrue(state.failed)
        assertTrue(state.message.endsWith("timeout"))
        assertFalse(state.busy)
    }
}
