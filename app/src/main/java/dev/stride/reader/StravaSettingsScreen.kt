package dev.stride.reader

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.time.Year

private val monthLabels = listOf(
    "" to "Месяц",
    "1" to "Янв", "2" to "Фев", "3" to "Мар", "4" to "Апр",
    "5" to "Май", "6" to "Июн", "7" to "Июл", "8" to "Авг",
    "9" to "Сен", "10" to "Окт", "11" to "Ноя", "12" to "Дек"
)

private val genderOptions = listOf(
    "" to "Не указан",
    "man" to "Мужской",
    "woman" to "Женский",
    "nonbinary" to "Небинарный",
    "prefer_not_say" to "Предпочитаю не указывать"
)

@Composable
internal fun StravaSettingsScreen(state: TimelineState, expired: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val colors = MaterialTheme.colorScheme

    var reloadKey by remember { mutableIntStateOf(0) }
    var loading by remember { mutableStateOf(true) }
    var saving by remember { mutableStateOf(false) }
    var loadError by remember { mutableStateOf<String?>(null) }

    var snapshot by remember { mutableStateOf<StravaSettingsSnapshot?>(null) }
    var profile by remember { mutableStateOf<ProfileSettingsData?>(null) }
    var display by remember { mutableStateOf<DisplaySettingsData?>(null) }
    var privacy by remember { mutableStateOf<PrivacySettingsData?>(null) }
    var email by remember { mutableStateOf<EmailSettingsData?>(null) }

    var firstName by remember { mutableStateOf("") }
    var lastName by remember { mutableStateOf("") }
    var birthDay by remember { mutableStateOf("") }
    var birthMonth by remember { mutableStateOf("") }
    var birthYear by remember { mutableStateOf("") }
    var gender by remember { mutableStateOf("") }
    var weightText by remember { mutableStateOf("") }
    var username by remember { mutableStateOf("") }
    var profileError by remember { mutableStateOf<String?>(null) }

    var showLocationDialog by remember { mutableStateOf(false) }
    var showHideAddressDialog by remember { mutableStateOf(false) }

    fun applyProfile(p: ProfileSettingsData) {
        profile = p
        firstName = p.firstName
        lastName = p.lastName
        birthDay = p.birthDay
        birthMonth = p.birthMonth
        birthYear = p.birthYear
        gender = p.gender
        weightText = p.weight
        username = p.username
        profileError = null
    }

    LaunchedEffect(reloadKey) {
        if (state.demo) {
            loading = false
            loadError = null
            return@LaunchedEffect
        }
        loading = true
        loadError = null
        try {
            val loaded = StravaSettingsApi.loadAll()
            snapshot = loaded
            applyProfile(loaded.profile)
            display = loaded.display
            privacy = loaded.privacy
            email = loaded.email
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: LoginRequired) {
            expired()
        } catch (err: Exception) {
            loadError = settingsError(err, "Не удалось загрузить настройки аккаунта")
        } finally {
            loading = false
        }
    }

    fun runAction(onErrorRevert: (() -> Unit)? = null, successMessage: String? = null, block: suspend () -> Unit) {
        if (saving) return
        saving = true
        scope.launch {
            try {
                block()
                if (successMessage != null) snackbar.showSnackbar(successMessage)
            } catch (cancelled: CancellationException) {
                onErrorRevert?.invoke()
                throw cancelled
            } catch (_: LoginRequired) {
                onErrorRevert?.invoke()
                expired()
            } catch (err: Exception) {
                onErrorRevert?.invoke()
                snackbar.showSnackbar(settingsError(err, "Не удалось сохранить настройку"))
            } finally {
                saving = false
            }
        }
    }

    val photoPicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        val p = profile ?: return@rememberLauncherForActivityResult
        if (uri == null) return@rememberLauncherForActivityResult
        runAction(successMessage = "Фото профиля обновлено") {
            val updated = StravaSettingsApi.uploadAvatar(context.applicationContext, uri, p.athleteId, p.formToken, p.csrfToken)
            applyProfile(updated)
        }
    }

    fun saveProfile() {
        val p = profile ?: return
        val trimmedFirst = firstName.trim()
        val trimmedLast = lastName.trim()
        if (trimmedFirst.isEmpty() || trimmedLast.isEmpty()) {
            profileError = "Укажите имя и фамилию."
            return
        }
        val parsedWeight = weightText.trim().replace(',', '.').toDoubleOrNull()
        if (weightText.isNotBlank() && (parsedWeight == null || parsedWeight < p.weightMin || parsedWeight > p.weightMax)) {
            profileError = "Вес должен быть от ${StravaSettingsParser.formatWeight(p.weightMin)} до ${StravaSettingsParser.formatWeight(p.weightMax)} ${p.weightLabel}."
            return
        }
        profileError = null
        val fields = linkedMapOf<String, Any?>(
            "firstname" to trimmedFirst,
            "lastname" to trimmedLast,
            "dateofbirth(1i)" to birthYear,
            "dateofbirth(2i)" to birthMonth,
            "dateofbirth(3i)" to birthDay,
            "username" to username.trim(),
            "modified" to ""
        )
        if (gender.isNotBlank()) fields["gender"] = gender
        if (parsedWeight != null) fields["weight"] = parsedWeight

        runAction(successMessage = "Профиль сохранён") {
            StravaSettingsApi.updateAthlete(p.athleteId, p.csrfToken, "/settings/profile", fields)
            applyProfile(
                p.copy(
                    firstName = trimmedFirst,
                    lastName = trimmedLast,
                    birthYear = birthYear,
                    birthMonth = birthMonth,
                    birthDay = birthDay,
                    gender = gender,
                    weight = parsedWeight?.let(StravaSettingsParser::formatWeight) ?: "",
                    username = username.trim()
                )
            )
        }
    }

    BackHandler(enabled = saving || showLocationDialog || showHideAddressDialog) {
        if (showLocationDialog && !saving) showLocationDialog = false
        else if (showHideAddressDialog && !saving) showHideAddressDialog = false
    }

    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
            TopBar("Настройки аккаунта", { if (!saving) state.pop() }) {
                if (!state.demo) {
                    IconButton(onClick = { reloadKey++ }, enabled = !loading && !saving) {
                        Icon(Icons.Default.Refresh, "Обновить", tint = Orange)
                    }
                }
            }
            if (loading || saving) LinearProgressIndicator(Modifier.fillMaxWidth(), color = Orange)
            else HorizontalDivider(color = colors.outlineVariant)

            Box(Modifier.widthIn(max = 680.dp).fillMaxSize()) {
                when {
                    state.demo -> ProfileNotice("Войдите в Strava, чтобы просматривать и изменять настройки аккаунта.")
                    loading && snapshot == null -> Unit
                    loadError != null && snapshot == null -> Column(
                        Modifier.fillMaxWidth().padding(20.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(requireNotNull(loadError), color = colors.error)
                        Button(
                            onClick = { reloadKey++ },
                            colors = ButtonDefaults.buttonColors(containerColor = Orange, contentColor = Color.White),
                            shape = ButtonShape
                        ) { Text("Повторить") }
                    }
                    else -> {
                        val p = profile
                        val d = display
                        val priv = privacy
                        val e = email
                        Column(
                            Modifier
                                .fillMaxSize()
                                .verticalScroll(rememberScrollState())
                                .padding(bottom = 24.dp)
                        ) {
                            if (p != null) {
                                Column(
                                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Text("Профиль", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                                    Row(
                                        Modifier.fillMaxWidth().padding(vertical = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                                    ) {
                                        Avatar("${p.firstName} ${p.lastName}".trim(), p.avatarUrl, Modifier.size(48.dp), fontSize = 16.sp)
                                        Text("Фото профиля", Modifier.weight(1f), fontSize = 14.sp, fontWeight = FontWeight.Medium)
                                        TextButton(
                                            onClick = { photoPicker.launch("image/*") },
                                            enabled = !saving,
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                                        ) { Text("Изменить", fontSize = 13.sp) }
                                        if (!p.avatarUrl.isNullOrBlank()) {
                                            TextButton(
                                                onClick = {
                                                    runAction(successMessage = "Фото удалено") {
                                                        applyProfile(
                                                            StravaSettingsApi.removeAvatar(p.athleteId, p.formToken, p.csrfToken)
                                                        )
                                                    }
                                                },
                                                enabled = !saving,
                                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                                            ) { Text("Удалить", color = colors.error, fontSize = 13.sp) }
                                        }
                                    }

                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        CompactTextField(
                                            firstName,
                                            { firstName = it; profileError = null },
                                            "Имя",
                                            modifier = Modifier.weight(1f),
                                            enabled = !saving,
                                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next)
                                        )
                                        CompactTextField(
                                            lastName,
                                            { lastName = it; profileError = null },
                                            "Фамилия",
                                            modifier = Modifier.weight(1f),
                                            enabled = !saving,
                                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next)
                                        )
                                    }

                                    Text("Дата рождения", fontSize = 12.sp, color = colors.onSurfaceVariant, modifier = Modifier.padding(start = 4.dp, top = 2.dp))
                                    BirthdaySelectorRow(
                                        day = birthDay,
                                        month = birthMonth,
                                        year = birthYear,
                                        enabled = !saving,
                                        onDay = { birthDay = it },
                                        onMonth = { birthMonth = it },
                                        onYear = { birthYear = it }
                                    )

                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                        CompactPillDropdown(
                                            options = genderOptions.filter { it.first.isNotEmpty() || gender.isEmpty() },
                                            selected = gender,
                                            prefix = "Пол: ",
                                            enabled = !saving,
                                            modifier = Modifier.weight(1.3f),
                                            onSelect = { gender = it }
                                        )
                                        CompactTextField(
                                            weightText,
                                            { weightText = it.filter { ch -> ch.isDigit() || ch == '.' || ch == ',' }; profileError = null },
                                            "Вес (${p.weightLabel})",
                                            modifier = Modifier.weight(0.9f),
                                            enabled = !saving,
                                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal, imeAction = ImeAction.Next)
                                        )
                                    }

                                    Row(
                                        Modifier
                                            .fillMaxWidth()
                                            .padding(vertical = 4.dp)
                                            .clip(RoundedCornerShape(18.dp))
                                            .background(colors.onSurface.copy(alpha = 0.07f))
                                            .clickable(enabled = !saving) { showLocationDialog = true }
                                            .padding(horizontal = 14.dp, vertical = 10.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Column(Modifier.weight(1f).padding(end = 8.dp)) {
                                            Text(
                                                p.locationDisplay.ifBlank { "Местоположение не указано" },
                                                fontSize = 14.sp,
                                                color = if (p.locationDisplay.isBlank()) colors.onSurfaceVariant else colors.onSurface,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            if (p.timezone.isNotBlank()) {
                                                Text(
                                                    if (p.isUpdatingZone) "Обновляется часовой пояс…" else p.timezone,
                                                    fontSize = 11.sp,
                                                    color = colors.onSurfaceVariant
                                                )
                                            }
                                        }
                                        Text("Изменить", fontSize = 13.sp, color = colors.primary, fontWeight = FontWeight.SemiBold)
                                    }

                                    CompactTextField(
                                        username,
                                        { username = it; profileError = null },
                                        "Ссылка профиля (username)",
                                        enabled = !saving,
                                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done)
                                    )
                                    if (username.isNotBlank()) {
                                        Text(
                                            "$ORIGIN/athletes/${username.trim()}",
                                            fontSize = 11.sp,
                                            color = colors.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.padding(start = 4.dp)
                                        )
                                    }

                                    profileError?.let {
                                        Text(it, color = colors.error, fontSize = 13.sp)
                                    }

                                    Button(
                                        onClick = ::saveProfile,
                                        enabled = !saving,
                                        modifier = Modifier.fillMaxWidth().padding(top = 4.dp).heightIn(min = 42.dp),
                                        colors = ButtonDefaults.buttonColors(containerColor = Orange, contentColor = Color.White),
                                        shape = ButtonShape
                                    ) { Text("Сохранить профиль", fontWeight = FontWeight.Bold) }
                                }
                            }

                            if (d != null && p != null) {
                                HorizontalDivider(thickness = 6.dp, color = colors.surfaceVariant)
                                Column(
                                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Text("Отображение", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                                    DisplaySwitchRow(
                                        label = "Единицы измерения",
                                        options = listOf("meters" to "Км / кг", "feet" to "Мили / фунты"),
                                        selected = d.measurementPreference
                                    ) { next ->
                                        if (saving) return@DisplaySwitchRow
                                        val prev = d
                                        display = d.copy(measurementPreference = next)
                                        runAction(onErrorRevert = { display = prev }, successMessage = "Единицы обновлены") {
                                            StravaSettingsApi.updateAthlete(
                                                p.athleteId, d.csrfToken, "/settings/display",
                                                mapOf("measurement_preference" to next, "modified" to "")
                                            )
                                            applyProfile(StravaSettingsApi.loadProfile())
                                        }
                                    }

                                    DisplaySwitchRow(
                                        label = "Температура",
                                        options = listOf(true to "°C (Цельсий)", false to "°F (Фаренгейт)"),
                                        selected = d.temperatureShowMetric
                                    ) { next ->
                                        if (saving) return@DisplaySwitchRow
                                        val prev = d
                                        display = d.copy(temperatureShowMetric = next)
                                        runAction(onErrorRevert = { display = prev }, successMessage = "Температура обновлена") {
                                            StravaSettingsApi.updateAthlete(
                                                p.athleteId, d.csrfToken, "/settings/display",
                                                mapOf("temperature_show_metric" to next, "modified" to "")
                                            )
                                        }
                                    }

                                    DisplaySwitchRow(
                                        label = "Спорт по умолчанию",
                                        options = listOf(0 to "Велоспорт", 1 to "Бег"),
                                        selected = d.athleteType
                                    ) { next ->
                                        if (saving) return@DisplaySwitchRow
                                        val prev = d
                                        display = d.copy(athleteType = next)
                                        runAction(onErrorRevert = { display = prev }, successMessage = "Спорт по умолчанию обновлён") {
                                            StravaSettingsApi.updateAthlete(
                                                p.athleteId, d.csrfToken, "/settings/display",
                                                mapOf("athlete_type" to next, "modified" to "")
                                            )
                                        }
                                    }

                                    DisplaySwitchRow(
                                        label = "Сортировка ленты",
                                        options = listOf(true to "Последние", false to "Персональная"),
                                        selected = d.prioritizeRecentFeed
                                    ) { next ->
                                        if (saving) return@DisplaySwitchRow
                                        val prev = d
                                        display = d.copy(prioritizeRecentFeed = next)
                                        runAction(onErrorRevert = { display = prev }, successMessage = "Сортировка ленты обновлена") {
                                            StravaSettingsApi.updateAthlete(
                                                p.athleteId, d.csrfToken, "/settings/display",
                                                mapOf("prioritize_recent_activities_feed" to next, "modified" to "")
                                            )
                                        }
                                    }
                                }
                            }

                            if (priv != null && p != null) {
                                HorizontalDivider(thickness = 6.dp, color = colors.surfaceVariant)
                                Column(
                                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Text("Приватность", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                                    priv.settings.forEach { setting ->
                                        DisplaySwitchRow(
                                            label = setting.title,
                                            options = setting.options.map { it.value to it.title },
                                            selected = setting.selectedValue
                                        ) { next ->
                                            if (saving) return@DisplaySwitchRow
                                            val prev = priv
                                            privacy = priv.copy(
                                                settings = priv.settings.map {
                                                    if (it.name == setting.name) it.copy(selectedValue = next) else it
                                                }
                                            )
                                            runAction(
                                                onErrorRevert = { privacy = prev },
                                                successMessage = "Настройка приватности обновлена"
                                            ) {
                                                StravaSettingsApi.updateAthlete(
                                                    p.athleteId,
                                                    priv.csrfToken,
                                                    "/settings/privacy",
                                                    mapOf(setting.name to next)
                                                )
                                            }
                                        }
                                    }

                                    val mv = priv.mapVisibility
                                    if (mv != null) {
                                        HorizontalDivider(Modifier.padding(top = 4.dp), color = colors.outlineVariant)
                                        Text(
                                            "Видимость карты",
                                            modifier = Modifier.padding(top = 2.dp),
                                            fontSize = 13.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = colors.primary
                                        )
                                        Row(
                                            Modifier
                                                .fillMaxWidth()
                                                .heightIn(min = 42.dp)
                                                .clip(RoundedCornerShape(8.dp))
                                                .toggleable(
                                                    value = mv.hideAllMaps,
                                                    enabled = !saving,
                                                    role = Role.Switch
                                                ) { checked ->
                                                    val prev = priv
                                                    val nextVisibility = if (checked) "only_me" else "everyone"
                                                    privacy = priv.copy(
                                                        mapVisibility = mv.copy(defaultActivityMapVisibility = nextVisibility)
                                                    )
                                                    runAction(
                                                        onErrorRevert = { privacy = prev },
                                                        successMessage = "Видимость карт обновлена"
                                                    ) {
                                                        StravaSettingsApi.updateAthleteSettings(
                                                            priv.csrfToken,
                                                            mv.athleteSettingsPath,
                                                            mapOf("default_activity_map_visibility" to nextVisibility)
                                                        )
                                                    }
                                                }
                                                .padding(vertical = 4.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Column(Modifier.weight(1f).padding(end = 10.dp)) {
                                                Text("Скрывать карты всех тренировок", fontSize = 13.sp, fontWeight = FontWeight.Medium)
                                                Text(
                                                    "Карты будущих тренировок видны только вам",
                                                    fontSize = 11.sp,
                                                    color = colors.onSurfaceVariant
                                                )
                                            }
                                            Switch(checked = mv.hideAllMaps, onCheckedChange = null, enabled = !saving)
                                        }

                                        Row(
                                            Modifier
                                                .fillMaxWidth()
                                                .padding(vertical = 2.dp)
                                                .clip(RoundedCornerShape(18.dp))
                                                .background(colors.onSurface.copy(alpha = 0.07f))
                                                .clickable(enabled = !saving) { showHideAddressDialog = true }
                                                .padding(horizontal = 14.dp, vertical = 10.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Column(Modifier.weight(1f).padding(end = 8.dp)) {
                                                Text("Скрытые адреса", fontSize = 14.sp, fontWeight = FontWeight.Medium)
                                                Text(
                                                    if (mv.numPrivateLocations == 0) "Нет скрытых адресов"
                                                    else "Скрыто адресов: ${mv.numPrivateLocations}",
                                                    fontSize = 11.sp,
                                                    color = colors.onSurfaceVariant
                                                )
                                            }
                                            Text(
                                                if (mv.numPrivateLocations == 0) "Добавить" else "Настроить",
                                                fontSize = 13.sp,
                                                color = colors.primary,
                                                fontWeight = FontWeight.SemiBold
                                            )
                                        }
                                    }
                                }
                            }

                            if (e != null && p != null) {
                                HorizontalDivider(thickness = 6.dp, color = colors.surfaceVariant)
                                Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
                                    Text("Email-уведомления", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                                    e.groups.forEachIndexed { groupIdx, group ->
                                        if (groupIdx > 0) {
                                            HorizontalDivider(Modifier.padding(top = 8.dp), color = colors.outlineVariant)
                                        }
                                        Text(
                                            group.title,
                                            modifier = Modifier.padding(top = 8.dp, bottom = 2.dp),
                                            fontSize = 13.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = colors.primary
                                        )
                                        group.items.forEach { item ->
                                            Row(
                                                Modifier
                                                    .fillMaxWidth()
                                                    .heightIn(min = 38.dp)
                                                    .clip(RoundedCornerShape(8.dp))
                                                    .toggleable(
                                                        value = item.checked,
                                                        enabled = !saving,
                                                        role = if (item.isNewsletter) Role.Switch else Role.Checkbox
                                                    ) { checked ->
                                                        val prevEmail = e
                                                        email = e.copy(
                                                            groups = e.groups.map { g ->
                                                                g.copy(items = g.items.map {
                                                                    if (it.key == item.key) it.copy(checked = checked) else it
                                                                })
                                                            }
                                                        )
                                                        val wireValue: Any = if (item.isNewsletter) (if (checked) 1 else 0) else checked
                                                        runAction(onErrorRevert = { email = prevEmail }) {
                                                            StravaSettingsApi.updateAthlete(
                                                                p.athleteId, e.csrfToken, "/settings/email",
                                                                mapOf(item.key to wireValue)
                                                            )
                                                        }
                                                    }
                                                    .padding(vertical = 4.dp),
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                Text(item.label, Modifier.weight(1f).padding(end = 10.dp), fontSize = 13.sp, lineHeight = 17.sp)
                                                if (item.isNewsletter) {
                                                    Switch(checked = item.checked, onCheckedChange = null, enabled = !saving)
                                                } else {
                                                    Checkbox(checked = item.checked, onCheckedChange = null, enabled = !saving)
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter))
            }
        }
    }

    val currentPrivacy = privacy
    val currentMapVisibility = currentPrivacy?.mapVisibility
    if (showHideAddressDialog && currentMapVisibility != null) {
        HideAddressDialog(
            path = currentMapVisibility.hideAddressPath,
            metric = (display?.measurementPreference ?: "meters") != "feet",
            expired = expired,
            onDismiss = { showHideAddressDialog = false },
            onCountChanged = { count ->
                privacy = privacy?.let { cur ->
                    cur.copy(mapVisibility = cur.mapVisibility?.copy(numPrivateLocations = count))
                }
            }
        )
    }

    val currentProfile = profile
    if (showLocationDialog && currentProfile != null) {
        LocationPickerDialog(
            initialText = currentProfile.locationDisplay,
            enabled = !saving,
            onDismiss = { showLocationDialog = false },
            onSelect = { chosen ->
                showLocationDialog = false
                val fields = if (chosen == null) {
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
                runAction(successMessage = "Местоположение обновлено") {
                    StravaSettingsApi.updateAthlete(currentProfile.athleteId, currentProfile.csrfToken, "/settings/profile", fields)
                    applyProfile(
                        currentProfile.copy(
                            city = chosen?.city.orEmpty(),
                            state = chosen?.state.orEmpty(),
                            country = chosen?.country.orEmpty(),
                            isUpdatingZone = chosen != null
                        )
                    )
                }
            }
        )
    }
}

@Composable
private fun <T> DisplaySwitchRow(
    label: String,
    options: List<Pair<T, String>>,
    selected: T,
    onSelect: (T) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(label, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(start = 2.dp))
        val idx = options.indexOfFirst { it.first == selected }.coerceAtLeast(0)
        ProfileSwitch(options.map { it.second }, idx) { chosen ->
            val value = options[chosen].first
            if (value != selected) onSelect(value)
        }
    }
}

@Composable
private fun BirthdaySelectorRow(
    day: String,
    month: String,
    year: String,
    enabled: Boolean,
    onDay: (String) -> Unit,
    onMonth: (String) -> Unit,
    onYear: (String) -> Unit
) {
    val maxYear = remember { Year.now().value - 13 }
    val yearOptions = remember(maxYear) {
        listOf("" to "Год") + (maxYear downTo (maxYear - 110)).map { it.toString() to it.toString() }
    }
    val dayOptions = remember {
        listOf("" to "День") + (1..31).map { it.toString() to it.toString() }
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        CompactPillDropdown(dayOptions, day, enabled = enabled, modifier = Modifier.weight(0.85f), onSelect = onDay)
        CompactPillDropdown(monthLabels, month, enabled = enabled, modifier = Modifier.weight(1.1f), onSelect = onMonth)
        CompactPillDropdown(yearOptions, year, enabled = enabled, modifier = Modifier.weight(1f), onSelect = onYear)
    }
}

@Composable
internal fun CompactPillDropdown(
    options: List<Pair<String, String>>,
    selected: String,
    prefix: String = "",
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onSelect: (String) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    val label = options.firstOrNull { it.first == selected }?.second ?: selected.ifBlank { options.first().second }
    Box(modifier.padding(vertical = 4.dp)) {
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 38.dp)
                .clip(RoundedCornerShape(18.dp))
                .background(colors.onSurface.copy(alpha = 0.07f))
                .clickable(enabled = enabled) { expanded = true }
                .padding(start = 12.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                "$prefix$label",
                Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                fontSize = 14.sp,
                color = if (enabled) colors.onSurface else colors.onSurface.copy(alpha = 0.5f)
            )
            Icon(Icons.Default.ArrowDropDown, null, Modifier.size(18.dp), tint = colors.onSurfaceVariant)
        }
        DropdownMenu(expanded, { expanded = false },
            modifier = Modifier.heightIn(max = LocalConfiguration.current.screenHeightDp.dp * 0.78f)) {
            options.forEach { (value, text) ->
                DropdownMenuItem(
                    text = { Text(text, color = if (value == selected) Orange else colors.onSurface) },
                    trailingIcon = { if (value == selected) Icon(Icons.Default.Check, null, tint = Orange) },
                    onClick = { expanded = false; onSelect(value) }
                )
            }
        }
    }
}

@Composable
private fun LocationPickerDialog(
    initialText: String,
    enabled: Boolean,
    onDismiss: () -> Unit,
    onSelect: (LocationSuggestion?) -> Unit
) {
    var query by remember { mutableStateOf(initialText) }
    var searching by remember { mutableStateOf(false) }
    var results by remember { mutableStateOf<List<LocationSuggestion>>(emptyList()) }
    var searchError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(query) {
        val q = query.trim()
        if (q.length < 2) {
            results = emptyList()
            searchError = null
            searching = false
            return@LaunchedEffect
        }
        delay(320)
        searching = true
        searchError = null
        try {
            results = StravaSettingsApi.searchLocations(q)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (err: Exception) {
            searchError = settingsError(err, "Ошибка поиска местоположения")
        } finally {
            searching = false
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Местоположение") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                RoundedSearch(query, "Поиск города", "Город или страна", modifier = Modifier.fillMaxWidth()) {
                    query = it
                }
                if (searching) LinearProgressIndicator(Modifier.fillMaxWidth(), color = Orange)
                searchError?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 13.sp) }
                Column(Modifier.heightIn(max = 260.dp).verticalScroll(rememberScrollState())) {
                    results.take(8).forEach { suggestion ->
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .clickable(enabled = enabled) { onSelect(suggestion) }
                                .padding(horizontal = 8.dp, vertical = 9.dp)
                        ) {
                            Text(suggestion.displayLabel, fontWeight = FontWeight.Medium, fontSize = 14.sp)
                        }
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    }
                    if (!searching && query.trim().length >= 2 && results.isEmpty() && searchError == null) {
                        Text("Ничего не найдено", Modifier.padding(8.dp), color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
                    }
                }
            }
        },
        dismissButton = {
            TextButton(onClick = { onSelect(null) }, enabled = enabled) {
                Text("Очистить", color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Закрыть") }
        }
    )
}

internal fun settingsError(err: Exception, fallback: String): String = when (err) {
    is HttpFailure -> StravaSettingsParser.parseErrorMessage(err.detail) ?: "$fallback (HTTP ${err.status})"
    else -> err.message?.takeIf { it.isNotBlank() } ?: fallback
}

private val coordinateInputRegex = Regex("""^\s*(-?\d+(?:\.\d+)?)\s*[, ]\s*(-?\d+(?:\.\d+)?)\s*$""")

private fun parseCoordinateSuggestion(query: String): LocationSuggestion? {
    val m = coordinateInputRegex.matchEntire(query) ?: return null
    val lat = m.groupValues[1].toDoubleOrNull()?.takeIf { it in -90.0..90.0 } ?: return null
    val lng = m.groupValues[2].toDoubleOrNull()?.takeIf { it in -180.0..180.0 } ?: return null
    val label = "Lat: $lat, Lng: $lng"
    return LocationSuggestion(
        title = label,
        locationText = label,
        city = "",
        state = "",
        country = "",
        lat = lat,
        lng = lng,
        formattedAddress = label
    )
}

@Composable
private fun HideAddressDialog(
    path: String,
    metric: Boolean,
    expired: () -> Unit,
    onDismiss: () -> Unit,
    onCountChanged: (Int) -> Unit
) {
    val scope = rememberCoroutineScope()
    val colors = MaterialTheme.colorScheme
    var reloadKey by remember { mutableIntStateOf(0) }
    var loading by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var data by remember { mutableStateOf<HideAddressData?>(null) }

    var query by remember { mutableStateOf("") }
    var searching by remember { mutableStateOf(false) }
    var results by remember { mutableStateOf<List<LocationSuggestion>>(emptyList()) }
    var searchError by remember { mutableStateOf<String?>(null) }
    var selectedLocation by remember { mutableStateOf<LocationSuggestion?>(null) }
    var selectedRadius by remember { mutableIntStateOf(600) }
    var actionMessage by remember { mutableStateOf<String?>(null) }
    var actionError by remember { mutableStateOf<String?>(null) }

    var confirmDelete by remember { mutableStateOf<PrivateLocationItem?>(null) }
    var confirmReposition by remember { mutableStateOf<PrivateLocationItem?>(null) }

    LaunchedEffect(reloadKey) {
        loading = true
        loadError = null
        try {
            val loaded = StravaSettingsApi.loadHideAddress(path)
            data = loaded
            if (loaded.radiiOptions.none { it.meters == selectedRadius }) {
                selectedRadius = loaded.radiiOptions.firstOrNull()?.meters ?: 600
            }
            onCountChanged(loaded.privateLocations.size)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: LoginRequired) {
            expired()
        } catch (err: Exception) {
            loadError = settingsError(err, "Не удалось загрузить скрытые адреса")
        } finally {
            loading = false
        }
    }

    LaunchedEffect(query, selectedLocation, data?.athleteLat, data?.athleteLng) {
        val q = query.trim()
        if (selectedLocation != null || q.length < 2) {
            results = emptyList()
            searchError = null
            searching = false
            return@LaunchedEffect
        }
        val coord = parseCoordinateSuggestion(q)
        if (coord != null) {
            results = listOf(coord)
            searchError = null
            searching = false
            return@LaunchedEffect
        }
        delay(320)
        searching = true
        searchError = null
        try {
            results = StravaSettingsApi.searchLocations(
                query = q,
                nearLat = data?.athleteLat,
                nearLng = data?.athleteLng,
                refererPath = path
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: LoginRequired) {
            expired()
        } catch (err: Exception) {
            searchError = settingsError(err, "Ошибка поиска адреса")
        } finally {
            searching = false
        }
    }

    fun runAddressAction(successText: String, onSuccess: () -> Unit = {}, block: suspend (HideAddressData) -> Unit) {
        val cur = data ?: return
        if (busy) return
        busy = true
        actionError = null
        actionMessage = null
        scope.launch {
            try {
                block(cur)
                val reloaded = StravaSettingsApi.loadHideAddress(path)
                data = reloaded
                onCountChanged(reloaded.privateLocations.size)
                onSuccess()
                actionMessage = successText
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: LoginRequired) {
                expired()
            } catch (err: Exception) {
                actionError = settingsError(err, "Не удалось выполнить операцию")
            } finally {
                busy = false
            }
        }
    }

    Dialog(
        onDismissRequest = { if (!busy) onDismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .widthIn(max = 560.dp)
                .fillMaxWidth()
                .fillMaxHeight(0.88f)
                .padding(12.dp),
            shape = RoundedCornerShape(18.dp),
            color = colors.surface
        ) {
            Column(Modifier.fillMaxSize()) {
                Row(
                    Modifier.fillMaxWidth().padding(start = 16.dp, end = 6.dp, top = 8.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "Скрытые адреса",
                        Modifier.weight(1f),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    IconButton(onClick = { reloadKey++ }, enabled = !loading && !busy) {
                        Icon(Icons.Default.Refresh, "Обновить", tint = Orange)
                    }
                    TextButton(onClick = onDismiss, enabled = !busy) {
                        Text("Закрыть")
                    }
                }
                if (loading || busy) LinearProgressIndicator(Modifier.fillMaxWidth(), color = Orange)
                else HorizontalDivider(color = colors.outlineVariant)

                Column(
                    Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    val loaded = data
                    if (loadError != null && loaded == null) {
                        Text(requireNotNull(loadError), color = colors.error, fontSize = 13.sp)
                        Button(
                            onClick = { reloadKey++ },
                            colors = ButtonDefaults.buttonColors(containerColor = Orange, contentColor = Color.White),
                            shape = ButtonShape
                        ) { Text("Повторить") }
                    } else if (loaded != null) {
                        Text(
                            "Скрывает старт и финиш тренировок в заданном радиусе вокруг адреса.",
                            fontSize = 12.sp,
                            color = colors.onSurfaceVariant
                        )

                        RoundedSearch(
                            query = query,
                            label = "Поиск адреса",
                            placeholder = "Улица, адрес или координаты",
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            query = it
                            selectedLocation = null
                            actionError = null
                            actionMessage = null
                        }
                        if (searching) LinearProgressIndicator(Modifier.fillMaxWidth(), color = Orange)
                        searchError?.let { Text(it, color = colors.error, fontSize = 12.sp) }

                        if (selectedLocation == null && results.isNotEmpty()) {
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                tonalElevation = 2.dp,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column {
                                    results.take(6).forEachIndexed { idx, suggestion ->
                                        if (idx > 0) HorizontalDivider(color = colors.outlineVariant)
                                        Text(
                                            suggestion.displayLabel,
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clickable(enabled = !busy) {
                                                    selectedLocation = suggestion
                                                    query = suggestion.displayLabel
                                                    results = emptyList()
                                                    actionError = null
                                                }
                                                .padding(horizontal = 12.dp, vertical = 10.dp),
                                            fontSize = 13.sp
                                        )
                                    }
                                }
                            }
                        } else if (selectedLocation == null && !searching && query.trim().length >= 2 && searchError == null && results.isEmpty()) {
                            Text("Ничего не найдено", fontSize = 12.sp, color = colors.onSurfaceVariant)
                        }

                        val radiusOptions = loaded.radiiOptions.map {
                            it.meters.toString() to StravaSettingsParser.formatPrivacyRadius(it.meters, metric)
                        }
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            CompactPillDropdown(
                                options = radiusOptions,
                                selected = selectedRadius.toString(),
                                prefix = "Радиус: ",
                                enabled = !busy,
                                modifier = Modifier.weight(1f),
                                onSelect = { chosen -> chosen.toIntOrNull()?.let { selectedRadius = it } }
                            )
                            Button(
                                onClick = {
                                    val loc = selectedLocation ?: return@Button
                                    runAddressAction(
                                        successText = "Адрес добавлен",
                                        onSuccess = {
                                            query = ""
                                            selectedLocation = null
                                        }
                                    ) { cur ->
                                        StravaSettingsApi.createPrivateLocation(
                                            csrfToken = cur.csrfToken,
                                            path = cur.createPath,
                                            radiusMeters = selectedRadius,
                                            lat = loc.lat,
                                            lng = loc.lng,
                                            address = loc.displayLabel
                                        )
                                    }
                                },
                                enabled = !busy && selectedLocation != null,
                                colors = ButtonDefaults.buttonColors(containerColor = Orange, contentColor = Color.White),
                                shape = ButtonShape
                            ) { Text("Добавить") }
                        }

                        actionError?.let { Text(it, color = colors.error, fontSize = 13.sp) }
                        actionMessage?.let { Text(it, color = colors.primary, fontSize = 13.sp) }

                        HorizontalDivider(color = colors.outlineVariant)
                        Text(
                            "Ваши адреса (${loaded.privateLocations.size})",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold,
                            color = colors.primary
                        )

                        if (loaded.privateLocations.isEmpty()) {
                            Text("Нет скрытых адресов", fontSize = 13.sp, color = colors.onSurfaceVariant)
                        } else {
                            loaded.privateLocations.forEach { item ->
                                PrivateLocationCard(
                                    item = item,
                                    metric = metric,
                                    enabled = !busy,
                                    onReposition = { confirmReposition = item },
                                    onDelete = { confirmDelete = item }
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    val deleting = confirmDelete
    if (deleting != null) {
        AlertDialog(
            onDismissRequest = { confirmDelete = null },
            title = { Text("Удалить скрытый адрес?") },
            text = {
                Text(
                    if (data?.isAthleteUnder18 == true) {
                        "Карты тренировок рядом с «${deleting.address}» станут видимыми согласно вашим настройкам."
                    } else {
                        "Вы уверены, что хотите удалить «${deleting.address}»?"
                    }
                )
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = null }) { Text("Отмена") }
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = null
                    runAddressAction("Адрес удалён") { cur ->
                        StravaSettingsApi.deletePrivateLocation(cur.csrfToken, deleting.deletePath)
                    }
                }) { Text("Удалить", color = colors.error) }
            }
        )
    }

    val repositioning = confirmReposition
    if (repositioning != null) {
        AlertDialog(
            onDismissRequest = { confirmReposition = null },
            title = { Text("Сместить скрытую зону?") },
            text = {
                Text("Центр скрытой окружности для «${repositioning.address}» будет смещён случайным образом. Доступно не чаще раза в неделю.")
            },
            dismissButton = {
                TextButton(onClick = { confirmReposition = null }) { Text("Отмена") }
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmReposition = null
                    runAddressAction("Зона смещена") { cur ->
                        StravaSettingsApi.regeneratePrivateLocation(cur.csrfToken, repositioning.regeneratePath)
                    }
                }) { Text("Сместить") }
            }
        )
    }
}

@Composable
private fun PrivateLocationCard(
    item: PrivateLocationItem,
    metric: Boolean,
    enabled: Boolean,
    onReposition: () -> Unit,
    onDelete: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    var preview by remember(item.mapUrl) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(item.mapUrl) {
        preview = item.mapUrl?.let { url -> runCatching { Workouts.map(url) }.getOrNull() }
    }
    Surface(
        shape = RoundedCornerShape(14.dp),
        tonalElevation = 1.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            preview?.let { bmp ->
                Image(
                    bmp,
                    item.address,
                    Modifier.fillMaxWidth().height(120.dp).clip(RoundedCornerShape(10.dp)),
                    contentScale = ContentScale.Crop
                )
            }
            Text(item.address, fontSize = 14.sp, fontWeight = FontWeight.Medium)
            item.radiusMeters?.let { meters ->
                Text(
                    "Скрытый радиус: ${StravaSettingsParser.formatPrivacyRadius(meters, metric)}",
                    fontSize = 12.sp,
                    color = colors.onSurfaceVariant
                )
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(
                    onClick = onReposition,
                    enabled = enabled && !item.repositionRateLimited,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                ) {
                    Text(
                        if (item.repositionRateLimited) "Смещение недоступно" else "Сместить",
                        fontSize = 13.sp
                    )
                }
                TextButton(
                    onClick = onDelete,
                    enabled = enabled,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                ) {
                    Text("Удалить", color = colors.error, fontSize = 13.sp)
                }
            }
        }
    }
}
