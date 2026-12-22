package dev.stride.reader

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

// The settings requests an account page makes. Tests give their own.
internal interface AccountSettingsRequests {
    suspend fun loadAll(): StravaSettingsSnapshot
    suspend fun loadProfile(): ProfileSettingsData
    suspend fun updateAthlete(athleteId: String, csrfToken: String, refererPath: String, fields: Map<String, Any?>)
    suspend fun updateAthleteSettings(csrfToken: String, path: String = "/athlete_settings", settings: Map<String, Any?>)
    suspend fun removeAvatar(athleteId: String, formToken: String?, csrfToken: String): ProfileSettingsData
}

/** The profile fields as typed, before they are checked and sent. */
internal data class ProfileForm(
    val firstName: String = "",
    val lastName: String = "",
    val birthDay: String = "",
    val birthMonth: String = "",
    val birthYear: String = "",
    val gender: String = "",
    val weight: String = "",
    val username: String = ""
) {
    val weightValue get() = weight.trim().replace(',', '.').toDoubleOrNull()

    // Null when the form can be sent.
    fun problem(profile: ProfileSettingsData): String? {
        if (firstName.isBlank() || lastName.isBlank()) return "Укажите имя и фамилию."
        val value = weightValue
        if (weight.isNotBlank() && (value == null || value < profile.weightMin || value > profile.weightMax)) {
            return "Вес должен быть от ${StravaSettingsParser.formatWeight(profile.weightMin)} до " +
                "${StravaSettingsParser.formatWeight(profile.weightMax)} ${profile.weightLabel}."
        }
        return null
    }

    fun fields(): Map<String, Any?> = linkedMapOf<String, Any?>(
        "firstname" to firstName.trim(),
        "lastname" to lastName.trim(),
        "dateofbirth(1i)" to birthYear,
        "dateofbirth(2i)" to birthMonth,
        "dateofbirth(3i)" to birthDay,
        "username" to username.trim(),
        "modified" to ""
    ).apply {
        if (gender.isNotBlank()) this["gender"] = gender
        weightValue?.let { this["weight"] = it }
    }

    fun applyTo(profile: ProfileSettingsData) = profile.copy(
        firstName = firstName.trim(),
        lastName = lastName.trim(),
        birthYear = birthYear,
        birthMonth = birthMonth,
        birthDay = birthDay,
        gender = gender,
        weight = weightValue?.let(StravaSettingsParser::formatWeight) ?: "",
        username = username.trim()
    )

    companion object {
        fun of(p: ProfileSettingsData) =
            ProfileForm(p.firstName, p.lastName, p.birthDay, p.birthMonth, p.birthYear, p.gender, p.weight, p.username)
    }
}

internal fun locationFields(chosen: LocationSuggestion?): Map<String, Any?> = if (chosen == null) {
    mapOf("city" to "", "state" to "", "country" to "", "modified" to "")
} else {
    mapOf(
        "city" to chosen.city,
        "state" to chosen.state,
        "country" to chosen.country,
        "lat_lng" to listOf(chosen.lat, chosen.lng),
        "is_updating_zone" to true,
        "modified" to ""
    )
}

/**
 * The account settings page without Compose UI: the loaded pages, the profile form and every change.
 * A change shows its new value at once, goes to Strava and is rolled back when Strava refuses it.
 * Only one change runs at a time. [notify] gets the success or failure message for a snackbar.
 */
internal class AccountSettingsState(
    private val scope: CoroutineScope,
    private val expired: () -> Unit,
    private val notify: suspend (String) -> Unit,
    private val api: AccountSettingsRequests = StravaSettingsApi
) {
    val snapshot = Section<StravaSettingsSnapshot>()
    var profile by mutableStateOf<ProfileSettingsData?>(null)
        private set
    var display by mutableStateOf<DisplaySettingsData?>(null)
        private set
    var privacy by mutableStateOf<PrivacySettingsData?>(null)
        private set
    var email by mutableStateOf<EmailSettingsData?>(null)
        private set
    var form by mutableStateOf(ProfileForm())
        private set
    var formProblem by mutableStateOf<String?>(null)
        private set
    var saving by mutableStateOf(false)
        private set

    val metric get() = (display?.measurementPreference ?: "meters") != "feet"

    suspend fun load() {
        if (!snapshot.load(expired) { api.loadAll() }) return
        val loaded = snapshot.value ?: return
        applyProfile(loaded.profile)
        display = loaded.display
        privacy = loaded.privacy
        email = loaded.email
    }

    fun edit(change: (ProfileForm) -> ProfileForm) {
        form = change(form)
        formProblem = null
    }

    private fun applyProfile(p: ProfileSettingsData) {
        profile = p
        form = ProfileForm.of(p)
        formProblem = null
    }

    private fun change(success: String? = null, revert: (() -> Unit)? = null, block: suspend () -> Unit) {
        if (saving) return
        saving = true
        scope.launch {
            try {
                guarded(expired, block)
                    .onSuccess { if (success != null) notify(success) }
                    .onFailure {
                        revert?.invoke()
                        if (it !is LoginRequired) notify(settingsError(it, "Не удалось сохранить настройку"))
                    }
            } catch (cancelled: CancellationException) {
                revert?.invoke()
                throw cancelled
            } finally {
                saving = false
            }
        }
    }

    fun saveProfile() {
        val p = profile ?: return
        val sent = form
        formProblem = sent.problem(p)
        if (formProblem != null) return
        change("Профиль сохранён") {
            api.updateAthlete(p.athleteId, p.csrfToken, "/settings/profile", sent.fields())
            applyProfile(sent.applyTo(p))
        }
    }

    fun setLocation(chosen: LocationSuggestion?) {
        val p = profile ?: return
        change("Местоположение обновлено") {
            api.updateAthlete(p.athleteId, p.csrfToken, "/settings/profile", locationFields(chosen))
            applyProfile(p.copy(city = chosen?.city.orEmpty(), state = chosen?.state.orEmpty(),
                country = chosen?.country.orEmpty(), isUpdatingZone = chosen != null))
        }
    }

    fun uploadAvatar(upload: suspend (ProfileSettingsData) -> ProfileSettingsData) {
        val p = profile ?: return
        change("Фото профиля обновлено") { applyProfile(upload(p)) }
    }

    fun removeAvatar() {
        val p = profile ?: return
        change("Фото удалено") { applyProfile(api.removeAvatar(p.athleteId, p.formToken, p.csrfToken)) }
    }

    /** One field of /settings/display. Units change the weight label, so the profile is read again. */
    fun setDisplay(field: String, value: Any, updated: DisplaySettingsData, success: String) {
        val p = profile ?: return
        val previous = display ?: return
        if (saving) return
        display = updated
        change(success, revert = { display = previous }) {
            api.updateAthlete(p.athleteId, previous.csrfToken, "/settings/display", mapOf(field to value, "modified" to ""))
            if (field == "measurement_preference") applyProfile(api.loadProfile())
        }
    }

    fun setPrivacy(setting: PrivacyVisibilitySetting, value: String) {
        val p = profile ?: return
        val previous = privacy ?: return
        if (saving) return
        privacy = previous.copy(settings = previous.settings.map { if (it.name == setting.name) it.copy(selectedValue = value) else it })
        change("Настройка приватности обновлена", revert = { privacy = previous }) {
            api.updateAthlete(p.athleteId, previous.csrfToken, "/settings/privacy", mapOf(setting.name to value))
        }
    }

    fun hideAllMaps(hidden: Boolean) {
        val previous = privacy ?: return
        val maps = previous.mapVisibility ?: return
        if (saving) return
        val visibility = if (hidden) "only_me" else "everyone"
        privacy = previous.copy(mapVisibility = maps.copy(defaultActivityMapVisibility = visibility))
        change("Видимость карт обновлена", revert = { privacy = previous }) {
            api.updateAthleteSettings(previous.csrfToken, maps.athleteSettingsPath, mapOf("default_activity_map_visibility" to visibility))
        }
    }

    fun setEmail(item: EmailSettingItem, checked: Boolean) {
        val p = profile ?: return
        val previous = email ?: return
        if (saving) return
        email = previous.copy(groups = previous.groups.map { group ->
            group.copy(items = group.items.map { if (it.key == item.key) it.copy(checked = checked) else it })
        })
        // Newsletters take 1 and 0, the other boxes true and false.
        val wire: Any = if (item.isNewsletter) (if (checked) 1 else 0) else checked
        change(revert = { email = previous }) {
            api.updateAthlete(p.athleteId, previous.csrfToken, "/settings/email", mapOf(item.key to wire))
        }
    }

    // The hide-address dialog changes the count by itself.
    fun privateLocations(count: Int) {
        privacy = privacy?.let { it.copy(mapVisibility = it.mapVisibility?.copy(numPrivateLocations = count)) }
    }
}
