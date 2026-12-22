package dev.stride.reader

import dev.stride.reader.settings.AccountSettingsState
import dev.stride.reader.settings.locationFields
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AccountSettingsStateTest {
    private val profile = ProfileSettingsData(
        athleteId = "1", csrfToken = "t", formToken = null, avatarUrl = null, firstName = "A", lastName = "B",
        birthYear = "1990", birthMonth = "1", birthDay = "2", gender = "M", city = "", state = "", country = "",
        timezone = "", isUpdatingZone = false, weight = "70", weightLabel = "кг", weightMin = 20.0, weightMax = 300.0,
        username = "a"
    )
    private val snapshot = StravaSettingsSnapshot(
        "1", profile,
        DisplaySettingsData("d", "meters", true, 1, true),
        PrivacySettingsData("1", "p", listOf(PrivacyVisibilitySetting("profile_visibility", "Профиль", "everyone",
            listOf(PrivacyVisibilityOption("everyone", "Все"), PrivacyVisibilityOption("followers", "Подписчики")))),
            MapVisibilitySettings(0, "everyone", "everyone")),
        EmailSettingsData("e", listOf(EmailSettingGroup("G", listOf(EmailSettingItem("news", "N", false, isNewsletter = true)))))
    )

    private class FakeSettings(val snapshot: StravaSettingsSnapshot) : AccountSettingsRequests {
        val sent = mutableListOf<Pair<String, Map<String, Any?>>>()
        var refuse = false
        var profileLoads = 0
        override suspend fun loadAll() = snapshot
        override suspend fun loadProfile(): ProfileSettingsData {
            profileLoads++
            return snapshot.profile.copy(weightLabel = "lb")
        }
        override suspend fun updateAthlete(athleteId: String, csrfToken: String, refererPath: String, fields: Map<String, Any?>) {
            if (refuse) throw IllegalStateException("Strava rejected athlete update")
            sent += refererPath to fields
        }
        override suspend fun updateAthleteSettings(csrfToken: String, path: String, settings: Map<String, Any?>) {
            if (refuse) throw IllegalStateException("refused")
            sent += path to settings
        }
        override suspend fun removeAvatar(athleteId: String, formToken: String?, csrfToken: String) = snapshot.profile
    }

    private fun withState(api: FakeSettings, block: suspend AccountSettingsState.(MutableList<String>) -> Unit) = runBlocking {
        val messages = mutableListOf<String>()
        AccountSettingsState(this, { messages += it }, api).apply { load() }.block(messages)
    }

    @Test fun loadFillsTheFormFromTheProfile() {
        withState(FakeSettings(snapshot)) {
            assertEquals("A", form.firstName)
            assertEquals("70", form.weight)
            assertTrue(metric)
            assertFalse(snapshot.failed)
        }
    }

    @Test fun profileIsCheckedBeforeItIsSent() {
        val api = FakeSettings(snapshot)
        withState(api) {
            edit { it.copy(firstName = " ") }
            saveProfile()
            assertEquals("Укажите имя и фамилию.", formProblem)
            edit { it.copy(firstName = "C ", weight = "500") }
            assertNull(formProblem)
            saveProfile()
            assertTrue(formProblem!!.startsWith("Вес должен быть от 20"))
            assertTrue(api.sent.isEmpty())
            edit { it.copy(weight = "71,5") }
            saveProfile()
        }
        // The launched save finishes before runBlocking returns.
        val (path, fields) = api.sent.single()
        assertEquals("/settings/profile", path)
        assertEquals("C", fields["firstname"])
        assertEquals(71.5, fields["weight"])
        assertEquals("M", fields["gender"])
    }

    @Test fun savedProfileBecomesTheNewValue() {
        val api = FakeSettings(snapshot)
        lateinit var state: AccountSettingsState
        val messages = mutableListOf<String>()
        runBlocking {
            state = AccountSettingsState(this, { messages += it }, api)
            state.load()
            state.edit { it.copy(username = " new ") }
            state.saveProfile()
            assertTrue(state.saving)
            // A second change while one runs is ignored.
            state.hideAllMaps(true)
        }
        assertFalse(state.saving)
        assertEquals("new", state.profile!!.username)
        assertEquals(listOf("Профиль сохранён"), messages)
        assertEquals(1, api.sent.size)
    }

    @Test fun refusedChangeIsRolledBack() {
        val api = FakeSettings(snapshot).apply { refuse = true }
        lateinit var state: AccountSettingsState
        val messages = mutableListOf<String>()
        runBlocking {
            state = AccountSettingsState(this, { messages += it }, api)
            state.load()
            state.setPrivacy(snapshot.privacy.settings.first(), "followers")
            assertEquals("followers", state.privacy!!.settings.first().selectedValue)
        }
        assertEquals("everyone", state.privacy!!.settings.first().selectedValue)
        assertEquals(listOf("Strava rejected athlete update"), messages)
    }

    @Test fun unitsReloadTheProfileAndNewslettersSendNumbers() {
        val api = FakeSettings(snapshot)
        lateinit var state: AccountSettingsState
        runBlocking {
            state = AccountSettingsState(this, {}, api)
            state.load()
            state.setDisplay("measurement_preference", "feet", state.display!!.copy(measurementPreference = "feet"), "ok")
        }
        assertEquals(1, api.profileLoads)
        assertEquals("lb", state.profile!!.weightLabel)
        assertFalse(state.metric)
        assertEquals(mapOf("measurement_preference" to "feet", "modified" to ""), api.sent.single().second)
        runBlocking {
            state = AccountSettingsState(this, {}, api)
            state.load()
            state.setEmail(snapshot.email.groups[0].items[0], true)
        }
        assertEquals(mapOf("news" to 1), api.sent.last().second)
        assertTrue(state.email!!.groups[0].items[0].checked)
    }

    @Test fun clearedLocationSendsEmptyFields() {
        assertEquals(mapOf("city" to "", "state" to "", "country" to "", "modified" to ""), locationFields(null))
    }
}
