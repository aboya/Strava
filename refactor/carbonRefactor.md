# Пять ключевых рефакторингов Stride (`carbonRefactor`)

Ниже зафиксированы **ровно 5 архитектурных рефакторингов**, отобранных по критерию максимального системного эффекта для надёжности, производительности, автономности и скорости развития Stride — вне зависимости от трудоёмкости реализации.

---

## 1. Нативный HTTP/Auth/CSRF-стек и полный отказ от `WebView` / `CookieManager` как ядра сессии

### Диагноз в текущем коде
Главная цель проекта из `AGENTS.md` (*«самостоятельный Android-клиент с прямыми HTTP-запросами, без WebView»*) реализована наполовину — сетевой слой уже ходит через OkHttp, но фундамент сессии остаётся привязанным к Chromium `WebView` и глобальному синглтону `android.webkit.CookieManager`:

* **Двойной контур хранения сессии:** `StravaLogin.kt` (`SimpleCookieJar`, строки 30–142) выполняет вход через OkHttp, после чего вручную сериализует cookies строками в `CookieManager.getInstance()` (`exportCookies`, строки 104–122), а `Workouts.executeRequest` (`Workouts.kt:96–131`) на каждый запрос вынимает строку `cookies.getCookie(url)` и вручную записывает `Set-Cookie` обратно.
* **Обход единого пайплайна авторизации:** `Workouts.overlay` (`Workouts.kt:804–815`), `Workouts.flybyAvatar` (`Workouts.kt:832–845`) и диагностические вызовы в `Probes.kt` читают `CookieManager` напрямую — без сохранения ротируемых `Set-Cookie`, без обработки `401` / редиректа на `/login` и без единой политики доменов (`www.strava.com`, `cdn-1.strava.com`, `nene.strava.com`). Привязка к `CookieManager` делает невозможным запуск сетевого стека в чистых JVM-тестах без Android/WebView-окружения и требует ручного `CookieManager.getInstance().flush()` в `MainActivity.onStop` (`MainActivity.kt:80`).
* **God-object `Workouts.kt` (947 строк) и ручное копирование заголовков:** `Workouts` совмещает базовый HTTP-транспорт, 4 in-memory кеша картинок/аватарок (`avatars`, `thumbnails`, `photos`, `maps`), загрузку тайлов карты, Flyby, клубы, челленджи, сегменты, маршруты, профиль атлета и соцдействия. Параллельно `ActivityApi.kt` (591 строка), `StravaSettingsApi` (`StravaSettings.kt`, 988 строк) и `GearApi.kt` (423 строки) в 50+ местах вручную дублируют `User-Agent: RecaptchaMinter.DESKTOP_UA`, `X-Requested-With: XMLHttpRequest`, `Origin`, `Referer` и `Accept-Language: en-US`. Там, где `DESKTOP_UA` или `Accept-Language: en-US` забыты (`feed`, `activityHtml`, `calendar`, `clubDetail`, `challenges`), Strava может отдавать `403` либо локализованную HTML-вёрстку, ломающую парсеры.
* **Семикратное дублирование CSRF и лишние HTML-запросы:** токен извлекается независимо в `FeedActions.fromPage` (`Social.kt:95`), `StreamHeaders` (`WorkoutHtml.kt:42`), `ActivityActionParser.parseCsrfToken` (`ActivityActions.kt:52`), `StravaSettingsParser.parseCsrf` (`StravaSettings.kt:238`), `TrackUploadParser`, `ManualWorkoutParser` и `StravaLogin.CSRF_META`. Когда `FeedActions?` не проброшен через UI, методы `galleryRequest`, `challengeLeaderboard`, `clubCsrf`, `caption`, `segmentStars`, `activityCsrf` скачивают полную HTML-страницу (`/challenges`, `/clubs/{id}`, `/dashboard`, `/maps`, `/activities/{id}`) исключительно ради `<meta name="csrf-token">`.
* **Обрыв пользовательских операций при истечении сессии:** `LoginRequired` выбрасывает пользователя из текущего экрана в `Session.expired()`, вместо прозрачного фонового перелогина и повтора исходного запроса.

### Целевая архитектура
1. **Собственный `PersistentCookieJar` + `SessionVault`:** заменить `android.webkit.CookieManager` на потокобезопасный `CookieJar` поверх зашифрованного `AtomicFile` (Android Keystore AES-GCM, аналогично `AccountStore.kt`) с корректным RFC-сопоставлением поддоменов `.strava.com`. `Session.kt` освободить от `WebView` (`Screen.WEB`, JS-инъекций пароля/почты, `WebStorage`), оставив изолированный headless-мост только для `RecaptchaMinter` и явного fallback-входа при OTP/2FA (с односторонним импортом cookies в `SessionVault`).
2. **Единый `StravaHttpClient` с декларативными профилями запросов и авто-релогином:** оформить типизированные профили (`HtmlPage`, `RailsAjax`, `NextDataApi`, `AuthenticatedOverlay`, `PublicCdn`), централизованно гарантирующие заголовки (`DESKTOP_UA`, `Accept-Language: en-US`, `X-Requested-With`, `Origin`/`Referer`). Реализовать перехватчик/координатор сессии (`Mutex`-singleflight): при `401` или `302 -> /login` автоматически выполнять `StravaLogin.signIn` один раз для всех параллельных запросов и прозрачно повторять исходный вызов.
3. **Централизованный `CsrfVault`:** автоматически извлекать и обновлять CSRF-токен из каждого проходящего HTML-ответа в сетевом слое, полностью убрав протаскивание `FeedActions?` / `StreamHeaders?` через десятки сигнатур UI и лишние GET-запросы за токеном.
4. **Декомпозиция `Workouts`:** выделить декодирование и кеширование изображений/тайлов в `MediaImageLoader`, а доменные вызовы разнести по специализированным клиентам (`AthleteApi`, `ClubApi`, `ChallengeApi`, `SegmentApi`, `ExploreMapApi`, `SocialApi`) рядом с `ActivityApi`, `GearApi` и `StravaSettingsApi`.

### Максимальный эффект
* Завершается переход к полностью нативному HTTP-клиенту без runtime-зависимости от `WebView`/`CookieManager`.
* Исчезают ложные `403`, локализационные сбои вёрстки, лишние HTML-раундтрипы за CSRF и выбросы на экран логина при протухании cookie.
* Весь сетевой и авторизационный слой становится на 100% тестируемым в быстрых локальных JVM-тестах (`MockWebServer`) без Android-эмулятора.

### Проверка
* Локальные JVM unit-тесты на `PersistentCookieJar`, автоматическое обновление CSRF из HTML, singleflight-перелогин при `401`/`302` и профили заголовков.
* На устройстве: регрессионный прогон существующих `python deploy/probe.py` (`network`, `activity`, `athlete`, `club`, `challenge`, `profilesettings`, `gear`, `star`, `notifications`) + новая проба `session` (статус cookie-хранилища, возраст CSRF, проверка silent-refresh без раскрытия секретов).

---

## 2. Единое нормализованное реактивное хранилище сущностей (`ActivityRepository`) и отказ от строковой доменной логики

### Диагноз в текущем коде
Данные о тренировках размазаны по несвязанным копиям `Workout` в памяти, а бизнес-логика опирается на локализованные русские UI-строки вместо строгих типов:

* **8+ независимых копий `Workout` и ручной fan-out мутаций:** одна и та же тренировка одновременно живёт по значению в `FeedStore.tabs[MINE]`, `FeedStore.tabs[FOLLOWING]`, `TrainingResults.rows` (`TrainingList.kt:42`), `TimelineState.selected`, стеке `Layer.Detail`, стеке `Layer.Discussion`, `Layer.Athlete.graph.workouts`, а также в локальных состояниях экранов (`recentFeed` в `ClubDetailScreen.kt:79`, `workouts` в `Layer.Photos`).
* **Рассинхронизация экранов и нарушение инварианта `ActivityStore`:** синхронизация держится на ручном обходе `TimelineState.replace` (`TimelineState.kt:285–297`) и двух разных эвристиках слияния полей — 20-польном `TimelineState.applyPageDetails` (`TimelineState.kt:86–109`) и инлайновом `.copy(...)` в `WorkoutScreen.kt:158`, плюс отдельных патчах `FeedStore.edited` для `CalendarState` и `WeekHistory`. Всё, что не попало в `TimelineState.replace` (например, вкладка «Тренировки» клуба `ClubDetailScreen.recentFeed`), **не обновляется** при лайке, комментарии, редактировании или удалении тренировки. Более того, `Workouts.clubRecentActivities` (`Workouts.kt:537`) и `Workouts.athlete` / `Workouts.interval` (`AthleteOverview.kt:238`) парсят тренировки в обход `ActivityApi` и **не записывают факты в `ActivityStore`**, нарушая правило из `AGENTS.md` и `docs/activity-store.md`.
* **Stringly-typed виды спорта и метрики:**
  * `Workout.sport: String` хранит смесь из 8 русских названий из `FeedParser.sports` (`"Бег"`, `"Велосипед"`, `"Трейл"`), непереведённых английских кодов Strava (`"VirtualRun"`, `"GravelRide"`, `"EBikeRide"`, `"MountainBikeRide"`) и отдельного словаря на 13 видов в `GearLabels.sportNames`. Из-за этого доменные проверки `Workout.usesShoes`, `Workout.hasEfforts`, `ActivityApi.streamTypes` (`ActivityApi.kt:173`), `summaryMetrics` (`Profile.kt:60`) и `WeekSport.of` (`Week.kt:15`) расходятся и ошибаются на неперечисленных видах спорта.
  * `Workout.metrics` хранит уже отформатированные для экрана строки (`List<Metric>`), после чего доменная логика (`ActivityApi.kt:159`, `DetailLoad.kt:138`, `Profile.kt:52`) парсит секунды обратно из русских подписей `clockSeconds(item.stat("В движении"))` и `item.stat("Общее время")`.
  * При имперских единицах аккаунта (`feet` / `miles`, переключаемых в самом же приложении в `StravaSettingsScreen.kt`) безусловные замены `.replace("km", "км")` и `.replace(Regex("\\bm\\b"), "м")` в `FeedParser.metricText` и `WorkoutHtml.details` искажают или неверно размечают значения.

### Целевая архитектура
1. **Нормализованный `ActivityRepository` (SQLite + реактивный in-memory слой):** объединить `ActivityStore` и `FeedCache` в единое хранилище, где каждая тренировка хранится один раз по `ActivityId` с поуровневой полнотой данных (`Summary`, `FeedEntry`, `FullDetail`) и правилами монотонного слияния (частичная карточка из календаря/клуба никогда не затирает загруженные детали, фото, тред комментариев или признак гонки).
2. **Списки как проекции `List<ActivityId>`:** ленты `MINE`/`FOLLOWING`, список «Тренировки», лента клуба, график атлета и календарь хранят только упорядоченные списки ID, курсоры пагинации и реактивно подписываются на `StateFlow<Map<ActivityId, Activity>>`. Любой кудос, комментарий, правка названия/спорта/экипировки, обрезка трека или удаление мгновенно и консистентно отражаются на всех открытых экранах без `TimelineState.replace`.
3. **Строгая доменная типизация СИ и `SportType`:** ввести единый `enum class SportType` (все wire-коды Strava, категории `isFoot`, `isRide`, `supportsEfforts`, иконки и локализованные названия) и типизированные числовые поля в СИ (`distanceMeters: Double?`, `movingSeconds: Int?`, `elapsedSeconds: Int?`, `elevationGainMeters: Double?`, `avgHeartRate: Int?`, `avgWatts: Int?`) с форматированием единиц измерения (метрические/имперские) исключительно в UI-слое.
4. **Единый шлюз записи фактов:** пропускать все парсеры, возвращающие активности (включая `ClubParser.recentActivities` и `AthleteParser`), через `ActivityRepository.upsert(...)`, гарантируя 100% соблюдение контракта `ActivityStore` для календаря и недельной сводки.

### Максимальный эффект
* Полностью исчезает целый класс багов рассинхронизации карточек, счётчиков лайков/комментариев, фото, экипировки и отметок гонок между лентой, клубами, профилем, списком тренировок и календарём.
* Устраняются скрытые ошибки определения вида спорта, потоков телеметрии и имперских/метрических единиц.
* Закладывается готовый фундамент для мгновенного офлайн-старта не только главной ленты, но и деталей ранее открытых тренировок.

### Проверка
* Unit-тесты на идемпотентное слияние `Activity` из разных источников (`feed` + `calendar` + `club` + `details` + `edit` + оптимистичный `kudo`/`comment` с откатом), маппинг всех `SportType` и конвертацию единиц.
* На устройстве: `python deploy/probe.py store A`, `calendar`, `week`, `club`, `comments A` и `activity A`.

---

## 3. Архитектура навигации, жизненного цикла и декомпозиция мега-экранов (Saveable Backstack + State-Hoisted Controllers)

### Диагноз в текущем коде
Управление состоянием экранов и навигацией построено вокруг одного объекта `Session(activity)`, без сохранения состояния процесса и с одновременным удержанием всего стека экранов в активном дереве Compose:

* **Потеря всего состояния при смерти процесса и системном пересоздании `Activity`:** `MainActivity.kt:55` создаёт `Session(this)` прямо в поле `ComponentActivity`. В 115 файлах проекта нет ни одного `ViewModel` / `SavedStateHandle`, а `rememberSaveable` используется только в `Charts.kt` и для одного флага в `WorkoutScreen.kt`. Флаг `android:configChanges="orientation|screenSize|keyboardHidden"` в `AndroidManifest.xml:37` маскирует лишь поворот экрана: смена системной темы, масштаба шрифта, режима split-screen/foldable или выгрузка фонового процесса Android (например, при открытии камеры для фото тренировки) полностью уничтожает стек навигации, открытые профили/тренировки, фильтры и несохранённые черновики форм (`WorkoutEditor`, `ManualWorkoutScreen`, `StravaSettingsScreen`).
* **Одновременная композиция всех экранов бэкстека в одном `Box`:** в `Timeline.kt:129–188` (`state.layers.forEachIndexed { level, layer -> ... }`) каждый открытый поверх ленты экран остаётся смонтированным и активным в Compose одновременно со всеми предыдущими слоями (и с `WorkoutDetail` / `FeedPage` под ними, без `SaveableStateHolder` и даже без `clearAndSetSemantics` для перекрытых слоёв). При глубоком переходе (`Лента → Атлет → Тренировка → Сегмент → Атлет → Клуб → Тренировка → Карта`) в памяти и графе композиции одновременно живут 7–8 тяжёлых деревьев с `Canvas`, битмапами, тайлами и активными `LaunchedEffect`.
* **Четыре несовместимых механизма навигации одновременно:**
  1. `Session.screen` (`HOME`, `FEED`, `LOGIN`, `CHECK`, ...) + булев флаг `settings` в `MainActivity.kt:87`;
  2. Пять взаимоисключающих флагов вкладок (`favoritesOpen`, `training.open`, `store.calendarOpen`, `recordOpen`, `store.selected`) в `Timeline.kt:217–224`;
  3. Пара `state.selected: Workout?` + список `state.layers: SnapshotStateList<Layer>` в `TimelineState.kt`;
  4. **8 вложенных суб-экранов на локальных `Boolean`/enum с ранними `return` прямо внутри `WorkoutScreen.kt:238–351`** (`fullMap`, `showingFlyby`, `showingGroup`, `segment != null`, `showingMatched`, `showingResults`, `editSubScreen` на 4 экрана, диалоги), каждый со своим `BackHandler`.
* **Монолитные Composable-файлы по 800–1360 строк со встроенной сетевой оркестрацией:** `ClubDetailScreen.kt` (1359 строк), `StravaSettingsScreen.kt` (1302 строки), `WorkoutScreen.kt` (1103 строки), `ActivityEditScreens.kt` (1087 строк), `GearScreen.kt` (822 строки), `ChallengeLeaderboardScreen.kt` (709 строк) хранят по 15–25 `remember { mutableStateOf(...) }`, счётчики повторов (`detailNonce`, `lbNonce`, `recentNonce`, `postsNonce`), курсорную пагинацию и обработку ошибок прямо внутри `@Composable`. Из-за этого логику экранов невозможно покрыть unit-тестами, а `Probes.kt` вынужден вручную дублировать сценарии загрузки экранов.

### Целевая архитектура
1. **Единый сериализуемый `NavStack<AppRoute>` + `SaveableStateHolder`:** заменить 4 разрозненных механизма навигации единым типизированным стеком маршрутов (`Parcelable` / компактная сериализация в `SavedStateHandle`), где корневые вкладки имеют независимые сохранённые под-стеки или состояния скролла, а суб-экраны тренировки (`Flyby`, `Segment`, `MatchedRuns`, `Results`, `Edit`, `Crop`, `MapVisibility`, `CreateSegment`) становятся полноценными маршрутами стека. В каждый момент времени в Compose монтируется **только верхний активный экран** (плюс модальный диалог, если открыт), тогда как скролл и черновики предыдущих экранов сохраняются в `SaveableStateHolder` и переживают process death.
2. **Отвязка графа зависимостей от `ComponentActivity`:** перенести владение репозиториями, сессией и навигацией из `Session(owner: ComponentActivity)` в application/process-уровень + `ViewModel` (или чистый `RetainedScope` + `SavedStateRegistry`), устранив утечки `Activity` и `WebView`.
3. **Вынос бизнес-логики из мега-Composable в чистые Kotlin `ScreenController`ы и общий `PagedResource<T, C>`:** выделить контроллеры состояния (`WorkoutDetailController`, `ClubDetailController`, `StravaSettingsController`, `GearController`, `ActivityStreamEditorController`) на `StateFlow`, а однотипный код пагинации/ретраев в 8 экранах заменить единым тестируемым примитивом `PagedLoader`. UI-файлы разбиваются на чистые stateless-компоненты отображения.

### Максимальный эффект
* Кратное снижение потребления RAM и нагрузки на рекомпозицию при глубокой навигации (в дереве Compose живёт 1 экран вместо всего стека).
* Приложение перестаёт терять открытый экран и введённый пользователем текст при сворачивании в фон, вызове системной камеры или смене конфигурации окна.
* `ProbeReceiver` (`deploy/probe.py`) и локальные unit-тесты получают возможность вызывать **те же самые контроллеры экранов**, что и UI, в полном соответствии с `AGENTS.md`.

### Проверка
* Unit-тесты на переходы `NavStack`, сериализацию/восстановление маршрутов и черновиков после симуляции смерти процесса, а также unit-тесты `ScreenController`ов и `PagedLoader`.
* На устройстве: проверка сохранения экрана/черновиков через `adb shell am kill dev.stride.reader` в фоне и прогон проб `layout`, `club`, `challenge`, `profilesettings`, `gear`.

---

## 4. Декомпозиция и O(1)-масштабирование подсистемы записи трека (`record/`)

### Диагноз в текущем коде
Подсистема записи тренировки (`TrackRecorderService.kt` — 1460 строк, `RecordScreen.kt` — 805 строк, `FitFile.kt` — 702 строки, `BleSensors.kt` — 615 строк) — самый критичный real-time узел приложения, где ошибки ведут к потере реальной тренировки, просадке батареи или отвалу датчиков. Сейчас в нём три фундаментальных архитектурных дефекта:

* **Квадратичная O(N²) деградация дискового I/O, CPU и памяти по мере длины тренировки (на частоте 1 Гц):**
  1. `FitWriter.appendRecord` (`FitFile.kt:245–260`) на **каждую** принятую точку (раз в секунду) вызывает `syncHeaderAndTrailerCrc(flush = false)` (`FitFile.kt:345`), который вызывает `computeChannelCrc(dataEndOffset)` (`FitFile.kt:356–370`) — перематывает `FileChannel` на байт `0` и **перечитывает весь `.fit`-файл с диска блоками по 4 КБ с нуля каждую секунду**. На 5-часовом заезде (18 000 точек) это порождает ~5 ГБ избыточного чтения файла ради пересчёта 2 байт CRC-16.
  2. На каждую принятую точку `TrackRecorderService.kt:1165` копирует весь список `filter.currentPoints()` (`records.toList()`) в `RecordingState`, который к тому же ежесекундно копируется таймером в `startTimerLoop` (`TrackRecorderService.kt:1051–1059`). На UI-потоке `RecordScreen.kt:271–273` (`state.points.map { geoPoint(it.lat, it.lon) }`) каждую секунду заново аллоцирует список всех `N` точек и заново проецирует всю историю маршрута через тригонометрию Меркатора (`sin`/`ln`), после чего перестраивает полный `Canvas` `Path` без упрощения геометрии и отсечения по viewport.
* **Дублирование управления железом между UI (`RecordScreen`) и сервисом (`TrackRecorderService`) и гонка BLE GATT на старте:**
  * В фазе `IDLE` `RecordScreen.kt:83–227` поднимает собственные слушатели `LocationManager` (дублируя выбор провайдера), собственный `SensorEventListener` компаса (дословно дублируя матричную математику `TYPE_ROTATION_VECTOR` / `ACCELEROMETER` + `MAGNETIC_FIELD` из сервиса) и **второй экземпляр `BleSensorManager`** (`previewBle`, строка 136), напрямую мутируя глобальный `TrackRecorder.update { ... }` из UI.
  * При нажатии «Старт» (`RecordScreen.kt:558, 575`) вызывается `previewBle.disconnectAll()`, рвущий уже установленные GATT-соединения с пульсометром/мощемером, и одновременно асинхронно стартует `TrackRecorderService`, создающий новый `BleSensorManager` и тут же вызывающий `connectConfigured()`. На BLE-стеке Android мгновенный `disconnect + close + connectGatt` к тому же датчику до истечения supervision timeout периферии регулярно провоцирует ошибки GATT (status 133) и многосекундную потерю пульса/мощности в начале записи.
  * В самом `BleSensorManager` (`BleSensors.kt:184, 297, 326, 535`) коллекция `gatts: HashMap<SensorRole, BluetoothGatt>` модифицируется из главного потока (`connectDevice`, `disconnectAll`) и параллельно читается/модифицируется из потока Binder-коллбэков Bluetooth (`onConnectionStateChange`) без единой синхронизации доступа к `gatts`.
* **1460-строчный God-Service и немонотонный таймер:** `TrackRecorderService` совмещает 7 обязанностей (Foreground Notification/WakeLock, два стека геолокации + `GnssStatus` + геоид `AltitudeConverter`, инерциальные датчики/компас/барометр, BLE, фильтрацию и запись FIT, таймер сессии и отладочное JSONL-логирование с десятками `if (BuildConfig.DEBUG)`). При этом учёт времени тренировки (`activeStartWallMs`, `accumulatedTimerMs` в `TrackRecorderService.kt:638, 660, 1054`) ведётся по `System.currentTimeMillis()` вместо монотонных часов `SystemClock.elapsedRealtime()`, из-за чего любая NTP-коррекция системного времени или смена пояса искажает длительность записи.

### Целевая архитектура
1. **Единый `HardwareSensorHub` с бесшовным переходом `PREVIEW → RECORDING`:** вынести работу с железом из `RecordScreen` и `TrackRecorderService` в единый потокобезопасный координатор уровня процесса (`LocationSourceEngine`, `CompassImuEngine`, единый потокобезопасный `BleSensorManager` с сериализацией всех GATT-операций на выделенном однопоточном диспетчере/акторе). Пока открыт экран записи в `IDLE`, хаб держит подписку в режиме превью; при нажатии «Старт» foreground-сервис перехватывает аренду (lease) уже подключённых BLE GATT-сессий и горячего GPS **без разрыва соединения**.
2. **Инкрементальный O(1) `FitWriter`:** хранить бегущий `runningCrc16` на позиции `dataEndOffset` (добавление новой 30-байтной записи обновляет CRC за 30 байт без чтения файла с диска). При in-place обновлении последних `K` записей сплайном (`updateRecordInPlace`) хранить в памяти кольцевой буфер последних `M` записей + контрольную точку `checkpointCrc` перед окном сплайна, чтобы пересчёт CRC никогда не читал историческую часть `.fit`-файла, а `channel.force(false)` выполнять батчами и на паузе/стопе.
3. **O(1) `LiveTrackBuffer` и развязка тика часов от геометрии:** отделить `StateFlow<Long>` секундного таймера (на монотонном `SystemClock.elapsedRealtime()`) от состояния трека; хранить точки маршрута в append-only буфере уже спроецированных `MapPoint` (с обновлением только хвоста при сплайн-коррекции и LOD-децимацией старых сегментов для `Canvas`), исключив ежесекундное копирование и перепроекцию всего массива.
4. **Чистая декомпозиция сервиса и телеметрии:** выделить чистый `RecordingSessionEngine` и интерфейс `RecordingDiagnosticSink` (`NoOp` в release, `JsonlTrackLogSink` в debug), сократив `TrackRecorderService` до тонкой обёртки жизненного цикла Android Foreground Service (~200 строк).

### Максимальный эффект
* Потребление CPU, аллокации на UI-потоке и дисковый I/O записи трека становятся строго **O(1)** и не растут что на 10-минутной пробежке, что на 12-часовом бревете/ультрамарафоне.
* Устраняются отвалы BLE-датчиков в момент старта записи, гонки потоков в `BleSensorManager` и скачки таймера при коррекции часов.
* Ядро записи можно тестировать детерминированно без Android `Service`.

### Проверка
* Расширение `RecordTest.kt`: стресс-тест `FitWriter` на 30 000 записей со сплайн-правками (побайтовое совпадение CRC с полным чтением `FitReader.read`), тесты монотонного таймера и state-machine перехода `PREVIEW → RECORDING → PAUSED → IDLE`.
* На устройстве: `python deploy/probe.py record`, `recordlog`, `recordreplay --source auto|gps|fused`.

---

## 5. Единый устойчивый конвейер парсинга веб-протокола Strava с изоляцией сбоев и диагностикой дрейфа вёрстки

### Диагноз в текущем коде
Так как Stride работает напрямую с веб-страницами и внутренними веб-эндпоинтами Strava (у которых нет публичного версионированного контракта), слой парсинга фактически играет роль бэкенд-адаптера всего приложения. Сейчас он фрагментирован по 25+ файлам без общей инфраструктуры:

* **Многократный DOM-парсинг и 4–6 разных способов извлечения одних и тех же структур:**
  * Один и тот же HTML-документ размером 0.5–1.5 МБ может парситься `Jsoup.parse` повторно в рамках одного сценария (основной парсер страницы + повторный разбор ради CSRF/форм).
  * `<script id="__NEXT_DATA__">` извлекается регулярным выражением в `Feed.kt:163`, через `script#__NEXT_DATA__` в `ActivityActions.kt:136`, через `#__NEXT_DATA__` в `Clubs.kt:398` и отдельно в `Library.kt`.
  * Встроенные React-компоненты (`[data-react-class=...]`), HTML-шаблоны внутри `<script id="...-template">` и JS-литералы в `<script>` разбираются десятком разных приёмов: от ручного скобочного сканера `StravaSettingsParser.extractBalanced` (`StravaSettings.kt:671`) и потокового `JsonReader` (`Calendar.kt:68`) до хрупких позиционных регулярок вроде `"""id":$id,"athlete_id":\d+[^{}]*?"start_date":"..." """` (`WorkoutHtml.kt:130`), которые ломаются при простой перестановке ключей JSON на стороне Strava.
* **15+ копий одних и тех же JSON-обёрток и два JSON-движка:** приватные хелперы `.str()`, `.string()`, `.field()`, `.text()`, `.bool()`, `.dbl()`, `.integer()` поверх `com.google.gson.JsonObject` скопированы более чем в 15 файлах с тонкими различиями в обработке `JsonNull`, чисел в строках (`"123"` vs `123`) и пустых строк; параллельно в `StravaLogin.kt` и `TrackLog.kt` используется `org.json.JSONObject`.
* **Хрупкость «всё или ничего» (`require` / `error` внутри парсеров экранов):** парсеры страниц (`WorkoutHtml.details`, `WorkoutHtml.edit`, `StravaSettingsParser`, `GearParser`, `TrainingPage.parse`, `AthleteParser.interval`) изобилуют жёсткими `require(...)`, `.single()` и `.asJsonObject`. Если Strava меняет один второстепенный виджет на странице тренировки или настроек (например, разметку блока экипировки, тега, коррекции высоты или одного элемента списка), исключение обрушивает разбор **всей страницы** в обезличенное `"Неизвестный формат данных"` (`DetailLoad.kt:31`) вместо того, чтобы показать пользователю остальные 95% экрана и зафиксировать точное место дрейфа схемы.

### Целевая архитектура
1. **Единое представление ответа `StravaDocument`:** парсить HTML через `Jsoup` ровно один раз на ответ, лениво индексируя:
   * CSRF-метаданные (интеграция с `CsrfVault` из п. 1);
   * дерево `__NEXT_DATA__` (`pageProps`);
   * карту всех `data-react-class -> List<JsonNode>` (включая вложенные `<script type="text/template">`);
   * безопасный экстрактор именованных JS-объектов/вызовов (`extractJsJsonAssignedTo(...)` на базе единого лексера скобок и строковых литералов вместо позиционных регулярок по полям JSON).
2. **Единый типобезопасный JSON-ридер (`JsonCursor`):** консолидировать весь разбор JSON вокруг одного набора null-safe и коэрцивных аксессоров (`stringOrNull`, `idString`, `intOrNull`, `doubleOrNull`, `booleanOrNull`, корректно читающих как числа, так и строки/BigDecimal-ранги Strava), убрав 15+ дубликатов по кодовой базе и смешанное использование `org.json`.
3. **Секционная изоляция отказов (`PartialResult<T>` + `SchemaWarning`):** разделить парсинг каждого крупного экрана на обязательное ядро (например, ID и заголовок тренировки) и независимые изолированные секции (метрики, медиа, комментарии, сегменты, Matched Runs, компаньоны, форма экипировки). Поломка селектора во второстепенной секции не роняет экран, а возвращает дефолт секции + записывает структурированный `SchemaWarning(endpoint, section, selector, reason)` в кольцевой буфер диагностики (без пользовательских данных и сырого HTML).
4. **Контрактные фикстуры и диагностика для ADB-проб:** подключить счётчик и список `SchemaWarning` к ответам `python deploy/probe.py`, чтобы при любом обновлении фронтенда Strava одна команда мгновенно показывала, какой именно селектор или JSON-путь изменился.

### Максимальный эффект
* Резко возрастает живучесть клиента при обновлениях сайта Strava: изменения во второстепенных блоках перестают ломать экраны целиком.
* Сокращается объём шаблонного парсинг-кода, ускоряется разбор тяжёлых HTML-страниц (один проход DOM вместо повторных `Jsoup.parse`), а диагностика изменений протокола Strava через `probe.py` ускоряется с часов ручного чтения дампов до секунд.

### Проверка
* Набор контрактных JVM unit-тестов на обезличенных HTML/JSON-фикстурах всех форматов (`__NEXT_DATA__`, `data-react-props`, шаблоны `<script>`, мутированные фикстуры с удалёнными/переставленными полями для проверки graceful degradation).
* На устройстве: поле `schemaWarnings` во всех сетевых пробах `python deploy/probe.py` (`activity`, `athlete`, `club`, `profilesettings`, `gear`, `manual`, `segments`, `routes`).

## Статус (2026-12-22)

Пункты объединены с `codexRefactor.md`. Что сделано по каждому и что осталось, описано в разделе «Статус» того документа.
