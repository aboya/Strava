package dev.stride.reader

import android.content.Context
import com.vpncore.catalog.VpnCatalog
import com.vpncore.catalog.VpnKind
import com.vpncore.catalog.VpnSettings
import com.vpncore.catalog.VpnStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.io.File

/** Типы каталога, которые предлагает Stride: все, кроме бесплатных серверов из публичных списков. */
object VpnKinds {
    private val publicLists = setOf("vpnobratno", "fastnode-ru-hy2", "vless-sub")
    val all: List<VpnKind> by lazy { VpnCatalog.kinds.filter { it.id !in publicLists } }

    fun find(id: String?): VpnKind? = all.firstOrNull { it.id == id }
}

/** Где лежит текст с настройками VPN: в нём пароли и ключи. */
interface VpnVault {
    fun read(): String?
    fun save(text: String)
}

/** Зашифрован ключом Android Keystore, как пароль от Strava. */
class EncryptedVpnVault(context: Context) : VpnVault {
    private val store = AccountStore(context, "vpn")
    override fun read(): String? = store.read()?.password
    override fun save(text: String) = store.save(Account("vpn", text))
}

/**
 * Выбранный тип VPN и настройки каждого типа: переключение типа не стирает введённое для другого.
 * Здесь же каталог хранит то, что тип получил сам, — регистрацию устройства WARP.
 */
class VpnProfiles(private val vault: VpnVault) : VpnStore {
    private var cached: VpnSettings? = null

    init {
        VpnCatalog.language = "ru"
    }

    @Synchronized
    private fun values(): VpnSettings = cached ?: try {
        VpnSettings.parse(vault.read())
    } catch (e: Exception) {
        // Ключ Keystore потерян: прочитать нечего, следующее сохранение начнёт заново.
        Debug.log("vpn settings unreadable: ${e.javaClass.simpleName}")
        VpnSettings()
    }.also { cached = it }

    @Synchronized
    private fun update(change: (VpnSettings) -> VpnSettings) {
        val next = change(values())
        vault.save(next.serialize())
        cached = next
    }

    val kind: VpnKind? get() = VpnKinds.find(values()[KIND])

    fun settings(kind: VpnKind): VpnSettings = kind.settings(VpnSettings.parse(values()[FORM + kind.id]))

    fun chosen(): Pair<VpnKind, VpnSettings>? = kind?.let { it to settings(it) }

    fun choose(kind: VpnKind, settings: VpnSettings) =
        update { it.with(KIND, kind.id).with(FORM + kind.id, settings.serialize()) }

    override fun load(key: String): String? = values()[STORE + key].ifEmpty { null }

    override fun save(key: String, value: String?) = update { it.with(STORE + key, value.orEmpty()) }

    private companion object {
        const val KIND = "kind"
        const val FORM = "form."
        const val STORE = "store."
    }
}

/** Настройки VPN для экрана. */
class VpnForm(val enabled: Boolean, val kind: VpnKind?, val settings: Map<String, VpnSettings>)

class VpnSettingsApi(context: Context) : VpnRequests {
    private val app = context.applicationContext
    private val network = NetworkSettings(app)
    private val profiles = VpnProfiles(EncryptedVpnVault(app))

    /** Передаёт настройки транспорту. Файлы прежнего подбора узлов по спискам больше не нужны. */
    fun attach() {
        VpnTransport.attach(profiles)
        listOf("vpn_lists.txt", "vpn_verified.txt").forEach { File(app.cacheDir, it).delete() }
    }

    override suspend fun form(): VpnForm = withContext(Dispatchers.IO) {
        VpnForm(network.readConfig().vpnEnabled, profiles.kind, VpnKinds.all.associate { it.id to profiles.settings(it) })
    }

    override suspend fun save(enabled: Boolean, kind: VpnKind, settings: VpnSettings) = withContext(Dispatchers.IO) {
        profiles.choose(kind, settings)
        val next = network.readConfig().copy(vpnEnabled = enabled)
        network.saveConfig(next)
        VpnTransport.stop()
        HttpTransport.configure(next)
    }

    override suspend fun check(kind: VpnKind, settings: VpnSettings) =
        runInterruptible(Dispatchers.IO) { VpnTransport.tryOut(kind, settings) }
}
