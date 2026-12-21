# Strava Web API (из дампов трафика `flows_*`)

Документ составлен по всем перехваченным HTTP-дампам `flows_*` в корне проекта и сопоставлен с текущей реализацией в `app/src/main/java/dev/stride/reader/`.
Все идентификаторы (`{activity_id}`, `{athlete_id}`, `{club_id}`, `{segment_id}`, `{effort_id}`, `{route_id}`, `{comment_id}`, `{post_id}`), имена, координаты, CSRF-токены, cookies и подписанные URL в примерах обезличены.

---

## Общие правила отправки запросов

- **Базовый origin**: `https://www.strava.com`
- **Авторизация**: веб-сессия передаётся через cookie `_strava4_session` (и сопутствующие cookies домена `.strava.com`).
- **CSRF-защита**:
  - Для AJAX / JSON-запросов (`POST`, `PUT`, `DELETE`, и иногда `GET`): заголовок `X-CSRF-Token: {csrf_token}` (берётся из `<meta name="csrf-token" content="...">` или `<meta name="csrf" content="...">`), плюс `X-Requested-With: XMLHttpRequest`, `Origin: https://www.strava.com`, `Referer: {страница-источник}`, `Accept: application/json, text/plain, */*` (или `text/javascript, application/javascript, */*`).
  - Для классических HTML-форм (`application/x-www-form-urlencoded`): в теле формы передаются `authenticity_token={csrf_token}` и, при эмуляции REST-метода в Rails, `_method=patch|put|delete|create` и `utf8=✓`.
- **User-Agent и локаль**: многие страницы и AJAX-эндпоинты требуют десктопный `User-Agent` (иначе Strava может вернуть `403` или мобильную заглушку) и `Accept-Language: en-US,en;q=0.9` для стабильного парсинга дат/форматов.

---

## Часть 1. Запросы из дампов, которых ЕЩЁ НЕТ в приложении

### 1. Подписки на атлетов (Follow / Unfollow)

#### `POST https://www.strava.com/athletes/{athlete_id}/follows`
- **Что делает**: подписывается на атлета (или отправляет запрос на подписку, если профиль приватный).
- **Где используется**: кнопка «Follow» в списке подписок/подписчиков и на странице профиля атлета (`flows_profile_folowers_comment`).
- **Как слать**:
  - Заголовки: `Content-Type: application/json`, `Accept: text/javascript, application/javascript, application/ecmascript, application/x-ecmascript`, `X-Requested-With: XMLHttpRequest`, `X-CSRF-Token: {csrf_token}`, `Origin: https://www.strava.com`, `Referer: https://www.strava.com/athletes/{owner_id}/follows?type=following`.
  - Тело JSON:
    ```json
    {
      "stm_source": "stm-source-follow-follows-index",
      "follow": {
        "following_id": 12345678,
        "follower_id": 87654321
      }
    }
    ```
  - Ответ (`200 OK`, JSON): `approved`, `follow_id`, `follower` (`id`, `id_str`, `name`, `num_followings`), `following` (`id`, `id_str`, `name`, `num_followers`).

#### `DELETE https://www.strava.com/athletes/{athlete_id}/follows/{follow_or_target_id}`
- **Что делает**: отписывается от атлета.
- **Где используется**: кнопка «Unfollow» в профиле и списке подписок (`flows_profile_folowers_comment`).
- **Как слать**:
  - Query: `stm_source=stm-source-follow-follows-index` (опционально).
  - Заголовки: `Accept: text/javascript, application/javascript, ...`, `X-Requested-With: XMLHttpRequest`, `X-CSRF-Token: {csrf_token}`, `Origin`, `Referer`.
  - Ответ: `204 No Content`.

---

### 2. Жалобы (Abuse Reporting)

#### `POST https://www.strava.com/api/next/data/reporting/report-questions`
- **Что делает**: загружает дерево вопросов и вариантов причины для жалобы на сущность (например, тренировку).
- **Где используется**: диалог «Flag / Report Activity» на странице тренировки (`flows_editActivity_clubs`).
- **Как слать**:
  - Заголовки: `Content-Type: application/json`, `Accept: application/json, text/plain, */*`, `X-Requested-With: XMLHttpRequest`, `X-CSRF-Token: {csrf_token}`, `Origin`, `Referer: https://www.strava.com/activities/{activity_id}`.
  - Тело JSON:
    ```json
    {
      "entityId": 1234567890,
      "entityType": "Activity"
    }
    ```
  - Ответ (`200 OK`, JSON): `reportQuestions` (`confirmationTitle`, `confirmationSubtitle`, `questions[]` с `key`, `questionType`, `title`, `choices`, `freeTextConfiguration`).

#### `POST https://www.strava.com/api/next/data/reporting/create-abuse-report`
- **Что делает**: отправляет жалобу с выбранными ответами на вопросы из `report-questions`.
- **Где используется**: подтверждение отправки жалобы на тренировку (`flows_editActivity_clubs`).
- **Как слать**:
  - Заголовки: те же, что и для `report-questions`.
  - Тело JSON:
    ```json
    {
      "reportableId": 1234567890,
      "reportableType": "Activity",
      "questionResponses": [
        { "questionKey": "report_parent_category", "choiceKey": "Questionable" },
        { "questionKey": "report_category", "choiceKey": "BadGpsData" }
      ]
    }
    ```
  - Ответ (`200 OK`, JSON): `{"createAbuseReport":{"createAbuseReport":{}}}`.

---

### 3. Тренировки, сегменты, усилия и массовое редактирование

#### `POST https://www.strava.com/api/next/data/segments/get-segments`
- **Что делает**: пакетно возвращает метаданные выбранных сегментов, метрики (`distance`, `avgGrade`, `elevHigh`, `elevLow`), статус верификации и URL картинки профиля рельефа.
- **Где используется**: боковая панель/карточка выбранного сегмента на карте `/maps` и `/maps/segments` (`flows_maps_challenges`, `flows_segmentList_routeList`, `flows_segmentMiss`).
- **Как слать**:
  - Заголовки: `Content-Type: application/json`, `Accept: application/json, text/plain, */*`, `X-Requested-With: XMLHttpRequest`, `X-CSRF-Token: {csrf_token}`, `Origin`, `Referer: https://www.strava.com/maps`.
  - Тело JSON:
    ```json
    {
      "segmentIds": [12345678],
      "leaderboardTypes": "Kom"
    }
    ```
  - Ответ (`200 OK`, JSON): `segments[]` с `metadata`, `measurements`, `elevationChart.url`.

#### `GET https://d3o5xota0a1fcr.cloudfront.net/v6/charts/{hash}`
- **Что делает**: скачивает PNG-картинку графика набора/профиля высоты сегмента, URL которой приходит в `elevationChart.url` из `get-segments` (или в списке сегментов).
- **Где используется**: превью профиля высоты сегмента на карте и в списках сегментов (`flows_maps_challenges`, `flows_segmentList_routeList`).
- **Как слать**: обычный `GET` без cookies и без заголовков Strava.

#### `GET https://www.strava.com/segment_efforts/{effort_id}` *(JSON-режим)*
- **Что делает**: в приложении сейчас используется **только** в HTML-режиме (`Accept: text/html`) ради `302` редиректа в `/activities/{activity_id}` (`Workouts.segmentActivity`). При запросе как AJAX возвращает JSON с полной статистикой конкретной попытки на сегменте.
- **Где используется**: выбор попытки сегмента на странице тренировки (`flows_activitiesfilter_additionaldetails_mapNavigation`, `flows_editActivity_clubs`, `flows_navigation`).
- **Как слать**:
  - Заголовки: `Accept: text/javascript, application/javascript, ...` (или `*/*`), `X-Requested-With: XMLHttpRequest`, `X-CSRF-Token: {csrf_token}`, `Referer: https://www.strava.com/activities/{activity_id}`.
  - Ответ (`200 OK`, JSON): `id`, `start_index`, `end_index`, `elapsed_time`, `moving_time`, `distance`, `avg_speed`, `max_speed`, `gap`, `avg_grade`, `elev_gain`, `elev_difference`, `avg_hr`, `max_hr`, `avg_watts`, `avg_cadence`, `max_cadence`, `vam`, `flagged`, `activity_leaderboard_eligible`, `effort_leaderboard_eligible`.

#### `GET https://www.strava.com/activities/{activity_id}/segments/{effort_id}`
- **Что делает**: возвращает HTML-страницу конкретной попытки прохождения сегмента внутри тренировки.
- **Где используется**: переход к деталям усилия сегмента из страницы тренировки (`flows_editActivity_clubs`).
- **Как слать**: обычный `GET` с `Accept: text/html,...` и cookie сессии.

#### `GET https://www.strava.com/frontend/segments/excluded_efforts`
- **Что делает**: возвращает список исключённых/помеченных (`flagged_efforts`) попыток сегментов для тренировки.
- **Где используется**: таблица сегментов на странице тренировки (`flows_editActivity_clubs`, `flows_navigation`).
- **Как слать**:
  - Query: `entity=activity&id={activity_id}`
  - Заголовки: `Accept: application/json, text/plain, */*`, `X-Requested-With: XMLHttpRequest`, `X-CSRF-Token: {csrf_token}`, `Referer: https://www.strava.com/activities/{activity_id}`.
  - Ответ (`200 OK`, JSON): `{"flagged_efforts":[...]}`.

#### `GET https://www.strava.com/feed/activity/{activity_id}/group_athletes`
- **Что делает**: возвращает список участников групповой тренировки (и ссылки на их тренировки).
- **Где используется**: раскрытие списка участников групповой активности в ленте (`flows_navigation`).
- **Как слать**:
  - Заголовки: `Accept: text/javascript, application/javascript, ...`, `X-Requested-With: XMLHttpRequest`, `X-CSRF-Token: {csrf_token}`, `Referer: https://www.strava.com/dashboard`.
  - Ответ (`200 OK`, JSON): `{"athletes":[{"id","id_str","url","name","firstname","avatar_url","activity_id","activity_link","is_following","is_private","location","member_type"},...]}`.

#### `POST https://www.strava.com/athlete/training_activities/bulk_update`
- **Что делает**: пакетно обновляет метаданные одной или нескольких тренировок (название, описание, спорт, видимость, приватность метрик, теги, снаряжение).
- **Где используется**: быстрое редактирование/сохранение параметров сразу после загрузки файла трека или в «Моих тренировках» (`flows_upload`).
- **Как слать**:
  - Заголовки: `Content-Type: application/json`, `Accept: text/javascript, application/javascript, ...`, `X-Requested-With: XMLHttpRequest`, `X-CSRF-Token: {csrf_token}`, `Origin`, `Referer: https://www.strava.com/upload/select`.
  - Тело JSON:
    ```json
    {
      "activities": [
        {
          "id": 1234567890,
          "name": "Morning Hike",
          "description": "",
          "private_note": "",
          "sport_type": "Hike",
          "visibility": "only_me",
          "commute": false,
          "trainer": false,
          "bike_id": null,
          "athlete_gear_id": null,
          "selected_polyline_style": "default",
          "perceived_exertion": "",
          "activity[tags][]": "",
          "activity[trainer]": "0",
          "start_time": "only_me",
          "calories": "only_me",
          "pace": "only_me",
          "power": "only_me",
          "heart_rate": "only_me",
          "stats_visibility": [
            { "type": "calories", "visibility": "only_me" },
            { "type": "heart_rate", "visibility": "only_me" },
            { "type": "pace", "visibility": "only_me" },
            { "type": "power", "visibility": "only_me" },
            { "type": "start_time", "visibility": "only_me" }
          ]
        }
      ]
    }
    ```
  - Ответ (`200 OK`, JSON): `{"success":true}`.

#### `GET https://www.strava.com/athlete/training/recently_deleted` и `GET https://www.strava.com/upload/recently_deleted`
- **Что делает**:
  - `/athlete/training/recently_deleted` — HTML-страница «Недавно удалённые» (корзина тренировок).
  - `/upload/recently_deleted` — JSON-список недавно удалённых тренировок, загружаемый этой страницей (`flows_activitiesfilter_additionaldetails_mapNavigation`).
- **Как слать**:
  - Страница: обычный `GET` с `Accept: text/html,...`.
  - JSON: `GET /upload/recently_deleted` с `Accept: text/javascript, application/javascript, ...`, `X-Requested-With: XMLHttpRequest`, `X-CSRF-Token: {csrf_token}`, `Referer: https://www.strava.com/athlete/training/recently_deleted`.

---

### 4. Профиль атлета, статистика и снаряжение

#### `GET https://www.strava.com/athletes/{athlete_id}/gear/bikes` и `GET https://www.strava.com/athletes/{athlete_id}/gear/shoes`
- **Что делает**: возвращают JSON-список велосипедов и кроссовок атлета (с `id`, `display_name`, `default`, `active`, `total_distance`, для обуви также `brand_name`, `model_name`, `notification_distance`).
- **Где используется**: подгрузка выпадающих списков снаряжения на форме создания/редактирования тренировки и в тренировках (`flows_upload` и большинство других дампов).
- **Как слать**:
  - Query: `_={timestamp_ms}` (cache-buster, опционально).
  - Заголовки: `Accept: text/javascript, application/javascript, ...`, `X-Requested-With: XMLHttpRequest`, `X-CSRF-Token: {csrf_token}`.

#### `GET https://www.strava.com/settings/gear`
- **Что делает**: HTML-страница управления снаряжением в настройках аккаунта (`flows_upload`, `flows_editActivity_clubs` и др.).
- **Как слать**: `GET` с cookie сессии (в браузере часто подгружается фоном / по клику на управление снаряжением).

#### `GET https://www.strava.com/athletes/{athlete_id}/relative_effort`
- **Что делает**: возвращает JSON с недельными баллами Relative Effort (разбивка по дням, бакетам, видам спорта и активностям).
- **Где используется**: виджет/блок Relative Effort в профиле, дашборде и деталях тренировки (`flows_activitiesfilter_additionaldetails_mapNavigation`, `flows_profile_folowers_comment`, `flows_login` и др.).
- **Как слать**:
  - Query: `num_weeks=7` (или другое число недель).
  - Заголовки: `Accept: application/json, text/plain, */*`, `X-Requested-With: XMLHttpRequest`, `X-CSRF-Token: {csrf_token}`.
  - Ответ (`200 OK`, JSON): `selected_week_index`, `trending_ratio`, `disclaimer_agreed`, `bucket_detail`, `weekly_scores[]` (`year`, `week`, `cumulative_score`, `daily_scores`, `buckets`, `activity_totals`, `activities`).

#### `GET https://www.strava.com/athletes/{athlete_id}/power_data`
- **Что делает**: возвращает HTML-фрагмент блока статистики мощности за период.
- **Где используется**: блок мощности на странице тренировок / деталей (`flows_activitiesfilter_additionaldetails_mapNavigation`, `flows_elevation`, `flows_upload` и др.).
- **Как слать**:
  - Query: `start={unix_seconds}&week_span=-1`.
  - Заголовки: `GET` с cookie сессии, `Accept: */*`.

#### `GET https://www.strava.com/athletes/{athlete_id}/prs`
- **Что делает**: возвращает JSON со списком дистанций (`record_type` в метрах: `1500`, `1609`, `3000`, `5000`, `10000`, `21097`, `42195` и т.д.), по которым у атлета есть PR (`flows_profile_folowers_comment`).
- **Как слать**: `GET` с `Accept: text/javascript, application/javascript, ...`, `X-Requested-With: XMLHttpRequest`, `X-CSRF-Token: {csrf_token}`.

#### `GET https://www.strava.com/athletes/{athlete_id}/segments/local_legend`
- **Что делает**: HTML-вкладка «Local Legends» в профиле атлета (`flows_profile_folowers_comment`).
- **Как слать**: `GET` с `Accept: text/html,...` и cookie сессии.

#### `GET https://www.strava.com/athletes/{athlete_id}/posts` и `GET https://www.strava.com/athletes/{athlete_id}/posts/feed`
- **Что делает**: HTML-вкладка постов атлета и JSON-лента постов этого атлета (`flows_profile_folowers_comment`).
- **Как слать**:
  - Страница: `GET /athletes/{athlete_id}/posts` (`Accept: text/html`).
  - Лента: `GET /athletes/{athlete_id}/posts/feed?feed_type=athlete_posts&athlete_id={athlete_id}` с `Accept: application/json, text/plain, */*`, `X-Requested-With: XMLHttpRequest`, `X-CSRF-Token: {csrf_token}`.
  - Ответ (`200 OK`, JSON): `{"entries":[...],"pagination":{"hasMore":false}}`.

---

### 5. Клубы и уведомления

#### `GET https://www.strava.com/frontend/athlete/notifications/num_new_notifications`
- **Что делает**: возвращает число непрочитанных уведомлений для значка колокольчика (присутствует почти во всех дампах).
- **Как слать**: `GET` с `Accept: application/json, text/plain, */*`, `X-Requested-With: XMLHttpRequest`, `X-CSRF-Token: {csrf_token}`.
- **Ответ (`200 OK`, JSON)**: целое число (например, `0` или `1`).

#### `GET https://www.strava.com/clubs/{club_id}/members`
- **Что делает**: HTML-страница участников клуба (`flows_editActivity_clubs`).
- **Как слать**: `GET` с `Accept: text/html,...` и cookie сессии.

#### `GET https://www.strava.com/clubs/{club_id}/posts/count_since`
- **Что делает**: возвращает число новых постов в клубе начиная с указанной отметки времени (`flows_clubs`, `flows_createpost_addcomment`, `flows_editActivity_clubs`).
- **Как слать**:
  - Query: `timestamp={unix_seconds}` (или `0`).
  - Заголовки: `Accept: text/javascript, application/javascript, ...`, `X-Requested-With: XMLHttpRequest`, `X-CSRF-Token: {csrf_token}`.
  - Ответ (`200 OK`, JSON): `{"count": N}`.

#### `GET https://www.strava.com/clubs/{club_id}/posts/new`
- **Что делает**: HTML-страница формы создания нового поста в клубе (`flows_createpost_addcomment`). Приложение сразу отправляет `POST /clubs/{club_id}/posts`, не загружая эту страницу.
- **Как слать**: `GET` с `Accept: text/html,...` и cookie сессии.

#### `GET https://www.strava.com/_next/data/{build_id}/clubs/{club_id}/posts/{post_id}.json`
- **Что делает**: Next.js prefetch данных поста клуба (`query: clubId, postId`); в дампе `flows_createpost_addcomment` отдавал `404` при переходе на SSR-страницу `/clubs/{club_id}/posts/{post_id}`.

---

### 6. Карты, маршруты, сегменты и тайлы

#### `GET https://www.strava.com/maps/segments`
- **Что делает**: HTML-страница обзора/поиска сегментов на карте (`flows_segmentList_routeList`).
- **Как слать**: `GET` с query `sType=9` (или другим типом спорта) и cookie сессии.

#### `GET https://www.strava.com/routes/{route_id}`
- **Что делает**: HTML-страница просмотра маршрута (`flows_segmentexport_addPhoto`). Приложение сейчас запрашивает только `/routes/{route_id}/export_gpx`.
- **Как слать**: `GET` с `Accept: text/html,...` и cookie сессии.

#### `GET https://www.strava.com/tiles/photos/{photo_id_or_z}/{x}/{y}`
- **Что делает**: векторные MVT-тайлы (`application/vnd.mapbox-vector-tile`) геолоцированных фотографий на карте `/maps` (`flows_maps_challenges`, `flows_segmentList_routeList`, `flows_segmentMiss`).
- **Как слать**: `GET` с cookie сессии, `Accept: */*`. Ответ `200` (MVT) или `404`, если тайл пустой.

#### `GET https://www.strava.com/tiles/pois/{z}/{x}/{y}`
- **Что делает**: векторные MVT-тайлы точек интереса (POI, стартовые точки и т.д.) на карте.
- **Где используется**: карты деталей тренировок и раздел Maps (`flows_maps_challenges`, `flows_editActivity_clubs`, `flows_upload` и др.).
- **Как слать**:
  - Query: `poi_category_groups=static,startPoint` (или набор групп).
  - Заголовки: `GET` с cookie сессии, `Accept: */*`.

#### `GET https://tiles.strava.com/map-styles/planet/releases/.../{style.json,sprite.json,sprite@2x.json}` и `GET https://tiles.strava.com/terrain/{quadkey}.hfz`
- **Что делает**: стили векторной карты Strava (`topo_light`) и бинарные тайлы рельефа `.hfz` (с query `groupId=...`), а также WASM/скрипты рендеринга карты на `https://wre-assets.prod.mapping.strava.com/...`.
- **Где используется**: Mapbox/MapLibre веб-карта на страницах тренировок, маршрутов и `/maps`.
- **Как слать**: `GET` без приватных form/JSON-полей (для `.hfz` передаётся `groupId`).

---

### 7. Загрузка и служебные веб-эндпоинты

#### `GET https://www.strava.com/upload` и `GET https://www.strava.com/upload/device`
- **Что делает**: `/upload` отдаёт `302` редирект на `/upload/device` (страница выбора способа загрузки с устройств; `flows_upload`). В приложении сразу открывается `/upload/select` или `/upload/manual`.

#### `GET https://www.strava.com/api/next/session/getKey`
- **Что делает**: служебный запрос клиентского веб-приложения с query `k`, `m`, `h` (base64 домена/ключа сессии); возвращает `{"matched":"true","n":{timestamp_ms}}` (встречается во всех браузерных дампах).

#### `GET https://www.strava.com/cmp`, `GET https://www.strava.com/cmp.js`, `POST https://www.strava.com/cmp-t`
- **Что делает**: Cookie Management Platform (CMP) веб-сайта Strava: загрузка конфигурации согласия и отправка события согласия (`POST /cmp-t` с JSON `event`, возвращает `{"success":true}`; `flows_login` и др.).

#### `GET https://www.strava.com/onboarding/continue`
- **Что делает**: промежуточная страница/редирект сразу после `POST /session` при входе в браузере (`flows_login`).

#### `GET https://www.strava.com/frontend/assets/{core|landing-pages}/locales/en-US/views.yml` и `GET https://www.strava.com/service_worker.js`
- **Что делает**: YAML-словари локализации веб-интерфейса и сервис-воркер веб-приложения.

---

## Часть 2. Запросы из дампов, которые УЖЕ ЕСТЬ в приложении

### 1. Вход и сессия (`StravaLogin.kt`)

| Метод и URL | Как слать | Что делает и где используется |
| --- | --- | --- |
| `GET /login` | `Accept: text/html`, десктопный `User-Agent` | Получает страницу входа и `<meta name="csrf" content="...">` (`StravaLogin.fetchCsrf`). |
| `POST /login/request_otp` | `multipart/form-data`: `auth_version=v4`, `g-recaptcha-response`, `g-recaptcha-sitekey-target=default`, `email`, `logging_in=true`, `country=""`; заголовки `X-CSRF-Token`, `X-Requested-With: XMLHttpRequest`, `Origin`, `Referer: /login` | Проверяет способ входа для email (`{"use_password":true}`). Используется в `StravaLogin.signIn`. |
| `POST /session` | `multipart/form-data`: `auth_version=v4`, `g-recaptcha-response`, `g-recaptcha-sitekey-target=default`, `country=""`, `email`, `remember_me=on`, `password`; те же заголовки | Выполняет вход по паролю и выдаёт cookie `_strava4_session` (`{"success":true,"load":"/onboarding/continue"}`). Используется в `StravaLogin.signIn`. |
| `GET /frontend/athletes/current` | `Accept: application/json`, `X-Requested-With: XMLHttpRequest` | Возвращает JSON с объектом `currentAthlete` (`id`, `id_str`, `is_subscriber`, ...). Используется в `ActivityApi.loadCreateSegment`. |

### 2. Лента, уведомления и соц. взаимодействия (`ActivityApi.kt`, `Workouts.kt`, `Social.kt`, `FeedActions`)

| Метод и URL | Как слать | Что делает и где используется |
| --- | --- | --- |
| `GET /dashboard` | Query: опционально `feed_type=my_activity` или `following` | Загружает первую страницу ленты (HTML с `__NEXT_DATA__`) и `csrf`-токен. `ActivityApi.feed`. |
| `GET /dashboard/feed` | Query: `feed_type`, `athlete_id`, `before`, опционально `cursor`; заголовки `Accept: application/json`, `X-Requested-With: XMLHttpRequest` | Пагинация ленты (`entries[]`, `pagination`). `ActivityApi.feed`. |
| `GET /frontend/athlete/notifications` | `FeedActions.read` (`Accept: application/json`, `X-Requested-With`, `X-CSRF-Token`, `Referer: /dashboard`) | Список уведомлений (колокольчик). `Workouts.notifications`. |
| `POST /frontend/athlete/notifications/mark_all_read` | `FeedActions.post` (пустой POST с `X-CSRF-Token`, `Origin`, `Referer`) | Помечает все уведомления прочитанными. `Workouts.markNotificationsRead`. |
| `GET /feed/activity/{activity_id}/kudos` | `FeedActions.read` | Список атлетов, поставивших kudo (`athletes[]`, `is_owner`, `kudosable`). `Workouts.likers`. |
| `POST /feed/activity/{activity_id}/kudo` | `FeedActions.prepare` (пустой POST с `X-CSRF-Token`) | Ставит kudo тренировке (`{"success":true}`). `Workouts.submit`. |
| `POST /feed/activity/{activity_id}/comment` | `FeedActions.prepare`, JSON `{"comment":"..."}` | Добавляет комментарий к тренировке. `Workouts.submit`. |
| `DELETE /feed/comment` | `FeedActions.prepare` / `X-CSRF-Token`, JSON `{"id": commentId}` | Удаляет комментарий (к тренировке или посту клуба). `Workouts.submit`, `Workouts.deleteFeedComment`. |
| `GET /comments/{comment_id}/reactions` | `FeedActions.read` | Список поставивших лайк комментарию (`athletes[]`, `reaction_count`). `Workouts.likers`. |
| `POST /comments/{comment_id}/reactions` | `FeedActions.prepare` (пустой POST с `X-CSRF-Token`) | Лайкает комментарий (`201 Created`). `Workouts.submit`. |
| `GET /athlete/mentionable_entities` | Query (опционально для комментов): `parent_type=activity&parent_id={activity_id}&surface_type=comment`; `Accept: application/json`, `X-Requested-With` | Список пользователей/клубов для `@упоминаний`. `Workouts.mentionableEntities`. |

### 3. Тренировки: просмотр, создание, загрузка, редактирование (`ActivityApi.kt`, `ManualWorkout.kt`, `TrackUpload.kt`, `Workouts.kt`)

| Метод и URL | Как слать | Что делает и где используется |
| --- | --- | --- |
| `GET /activities/{activity_id}` | Cookie сессии | HTML-страница тренировки: сводка, карта, сегменты, комментарии, `csrf-token`. `ActivityApi.details`. |
| `GET /activities/{activity_id}/streams` | Query: `stream_types[]` (`resting`, `altitude`, `heartrate`, `distance`, `time`, `watts`, `temp`, `cadence`, `latlng`, `privacy`, `grade_adjusted_distance`, `watts_calc`, в дампах также `grade_smooth`, `timer_time`, `moving`, `velocity_smooth`) + `_={ts}`; десктопный `User-Agent`, `X-Requested-With`, `X-CSRF-Token`, `Referer` | Потоки телеметрии для графиков, сплитов, профиля высоты, карты, GPX-экспорта и редакторов. `ActivityApi.streams`. |
| `GET /activities/{activity_id}/lap_efforts` | Десктопный `User-Agent`, `X-Requested-With`, `X-CSRF-Token`, `Referer` | JSON-массив кругов устройства (`start_index`, `end_index`, `distance`, `avg_hr`, `avg_speed`, `avg_cadence`, `avg_grade`). `ActivityApi.lapData`. |
| `POST /api/next/data/activities/best-efforts` | Десктопный `User-Agent`, `X-Requested-With`, `X-CSRF-Token`, `Origin`, `Referer: .../best-efforts`, JSON `{"id": activityId, "achievementEntityTypes": [...]}` | Лучшие усилия (`bestEfforts`) и достижения тренировки. `ActivityApi.bestEfforts`. |
| `GET /upload/manual` | Десктопный `User-Agent`, `Accept: text/html,...`, `Accept-Language: en-US`, `Referer: /upload/select` | HTML-форма ручного создания тренировки и `authenticity_token`. `ActivityApi.manualWorkoutForm`. |
| `POST /activities` | `application/x-www-form-urlencoded`: `utf8=✓`, `authenticity_token`, `activity[sport_type]`, `activity[name]`, `activity[distance]`, `activity[distance_unit]`, `activity[elapsed_time_hours|minutes|seconds]`, `activity[start_date_iso_8601]` (`yyyy-MM-ddT00:00:00.000Z`), `activity[start_date]` (`MM/dd/yyyy`), `activity[start_time_of_day]` (`h:mm a`), `activity[description]`, `activity[visibility]`, `activity[tags][]`, `activity[trainer]`, `activity[stats_visibility][...]` и др. скрытые поля формы; `Origin`, `Referer: /upload/manual` | Создаёт ручную тренировку и возвращает `302 Location: /activities/{activity_id}`. `ActivityApi.createManualWorkout` + `ManualWorkout.kt`. |
| `GET /upload/select` | `Accept: text/html,...`, `Referer: /upload/device` | HTML-страница загрузки файлов с `meta[name=csrf-token]`. `ActivityApi.fetchUploadCsrf`. |
| `POST /upload/files` | `multipart/form-data`: `_method=post`, `authenticity_token`, `files[]` (`.fit`); заголовки `X-CSRF-Token`, `X-Requested-With: XMLHttpRequest`, `Origin`, `Referer: /upload/select` | Загружает файл трека, возвращает массив с `id_str` (`uploadId`), `workflow`, `progress`. `ActivityApi.uploadFitTrack`. |
| `GET /upload/progress.json` | Query: `ids[]={uploadId}`; заголовки `Accept: application/json,...`, `X-Requested-With`, `Referer: /upload/select` | Опрос статуса обработки загруженного трека до `workflow=success` с объектом `activity`. `ActivityApi.uploadFitTrack`. |
| `GET /activities/{activity_id}/edit` | Cookie сессии | HTML-форма редактирования тренировки и медиа. `ActivityApi.editor`. |
| `POST /activities/{activity_id}` *(редактирование)* | `application/x-www-form-urlencoded`: `_method=patch`, `authenticity_token`, `activity[name|description|private_note|sport_type|visibility|athlete_gear_id|bike_id|perceived_exertion|trainer|tags[]|stats_visibility]`, `photos[uuid][rank|media_type|caption]`, `default_photo_id`, `commit=Save`; `Origin`, `Referer: .../edit` | Сохраняет изменения тренировки (`302` на `/activities/{id}`). `ActivityApi.save`. |
| `POST /activities/{activity_id}` *(удаление)* | `application/x-www-form-urlencoded`: `_method=delete`, `authenticity_token`; десктопный `User-Agent`, `Origin`, `Referer` | Удаляет тренировку (`302` на `/athlete/training`). `ActivityApi.deleteActivity`. |
| `GET /activities/{activity_id}/edit_map_visibility` | Cookie сессии | HTML-страница настройки скрытия участка карты (`csrf-token`). `ActivityApi.loadMapVisibility`. |
| `PUT /activities/{activity_id}/stream_privacy` | JSON `{"sub_streams":[[start,end],...],"length":N}`; `X-CSRF-Token`, `X-Requested-With`, `Origin`, `Referer: .../edit_map_visibility` | Сохраняет скрытые интервалы трека на карте (`202 Accepted`). `ActivityApi.saveMapVisibility`. |
| `GET /activities/{activity_id}/truncate` | Десктопный `User-Agent`, `Referer: /activities/{id}` | HTML-страница обрезки (crop) трека. `ActivityApi.loadTruncate`. |
| `POST /activities/{activity_id}/truncate` | `application/x-www-form-urlencoded`: `authenticity_token`, `start_index`, `end_index`; десктопный `User-Agent`, `Origin`, `Referer: .../truncate` | Запускает обрезку трека (`200` или `302`). `ActivityApi.truncateActivity`. |
| `GET /activities/truncate_status` | Query: `activity_id={activity_id}`; `X-CSRF-Token`, `X-Requested-With`, `Referer: .../truncate` | Проверяет завершение обрезки (`{"truncating":false}`). `ActivityApi.truncateActivity`. |
| `POST /activities/{activity_id}/swap_elevation_stream` | Query: `from_source=device|lookup`; form: `authenticity_token`, `_method=put`; десктопный `User-Agent`, `Origin`, `Referer` | Переключает источник высоты (`302`). `ActivityApi.swapElevationStream`. |
| `POST /activities/{activity_id}/refresh_achievements` | Form: `_method=post`, `authenticity_token`; десктопный `User-Agent`, `Origin`, `Referer` | Пересчитывает достижения на сегментах (`302`). `ActivityApi.refreshAchievements`. |
| `PUT /photos/metadata` | JSON `{"athlete_id","uuid","taken_at","media_type","location":{...}}`; `X-CSRF-Token`, `X-Requested-With`, `Origin`, `Referer` | Регистрирует загрузку фото/видео и выдаёт presigned S3 URL + `max_size`. `ActivityApi.uploadMedia`, `Workouts.createClubPost`. |
| `OPTIONS` / `PUT https://strava-photo-uploads-prod.s3-accelerate.amazonaws.com/{key}` | Чистый `PUT` с бинарным телом и `Content-Type` из `header` ответа `/photos/metadata`, без cookies и заголовков Strava | Загружает файл медиа на S3. `Workouts.upload`. |
| `PUT /media/{media_type}/{media_uuid}/add_caption` | JSON `{"caption":"..."}`; `X-CSRF-Token`, `X-Requested-With`, `Origin`, `Referer` | Обновляет подпись к фото/видео (`204 No Content`). `ActivityApi.caption`. |

### 4. Список тренировок и календарь (`ActivityApi.kt`, `Training.kt`, `Calendar.kt`)

| Метод и URL | Как слать | Что делает и где используется |
| --- | --- | --- |
| `GET /athlete/training` | `Accept-Language: en-US` | HTML со списком доступных видов спорта, тегов и снаряжения для фильтрации. `ActivityApi.trainingOptions`. |
| `GET /athlete/training_activities` | Query: `keywords`, `sport_type`, `tags`, `commute`, `private_activities`, `trainer`, `gear`, `search_session_id`, `new_activity_only`, `order`, `page`, `per_page`; десктопный `User-Agent`, `X-Requested-With`, `Referer: /athlete/training` | JSON-список собственных тренировок (`models[]`, `total`, `page`, `perPage`). `ActivityApi.training`. |
| `GET /athlete/calendar/{year}` | Cookie сессии (также `/athlete/calendar` без года для текущего года) | Годовой календарь активности в HTML. `ActivityApi.calendar`. |

### 5. Профиль атлета (`Workouts.kt`, `AthleteOverview.kt`, `AthleteTabs.kt`)

| Метод и URL | Как слать | Что делает и где используется |
| --- | --- | --- |
| `GET /athletes/{athlete_id}` | Десктопный `User-Agent`, `Accept-Language: en-US`, `Referer: /dashboard` | Профиль атлета: счётчики, график, последние фото и трофеи. `Workouts.athlete`. |
| `GET /athletes/{athlete_id}/avatar?size=medium` | Cookie сессии, без редиректа (берётся `Location`) | Резолвит CDN-URL аватара атлета (используется для Flyby). `Workouts.flybyAvatar`. |
| `GET /athletes/{athlete_id}/graph_date_range` / `interval` / `interval_type` | Query: `chart_type`, `interval_type`, `interval`, `year_offset`, `_{ts}`; десктопный `User-Agent`, `X-Requested-With`, `Accept: text/javascript,...` | Обновление графика тренировок в профиле. `Workouts.interval`. |
| `GET /athletes/{athlete_id}/profile_sidebar_comparison` | Query: `hl=en-US`, опционально `ytd_year`; десктопный `User-Agent`, `X-Requested-With` | Сводная статистика атлета за год / всё время. `Workouts.stats`. |
| `GET /athletes/{athlete_id}/follows` | Query: `type=following|followers`, `page`, `page_uses_modern_javascript=true`; десктопный `User-Agent` | HTML-список подписок и подписчиков. `Workouts.connections`. |
| `GET /athletes/{athlete_id}/segments/leader` | Query: `top_tens=true|false`, `activity_types[]`, `page`, `page_uses_modern_javascript=true` | HTML-список KOM/CR/Top-10 атлета. `Workouts.segments`. |
| `GET /athletes/{athlete_id}/trophy-case` | Десктопный `User-Agent` | HTML-страница всех трофеев челленджей атлета. `Workouts.trophies`. |

### 6. Клубы (`Workouts.kt`, `Clubs.kt`)

| Метод и URL | Как слать | Что делает и где используется |
| --- | --- | --- |
| `GET /clubs/search` | Query: `utf8=✓`, `text`, `sport_type`, `page`, опционально `location`, `[country]`, `[state]`, `[city]`, `[lat_lng]`; десктопный `User-Agent` | Мои клубы (без фильтров) и поиск клубов. `Workouts.myClubs`, `Workouts.searchClubs`. |
| `GET /api/v3/map-search` | Query: `q`, `limit=1` | Геокодер местоположения для фильтра поиска клубов. `Workouts.searchClubs`. |
| `GET /clubs/{club_id}` | Десктопный `User-Agent` | Страница клуба, описание, статус участника, `csrf-token`. `Workouts.clubDetail`. |
| `POST /clubs/{club_id}/members` | Form: `_method=create`, `authenticity_token`; `Origin`, `Referer: /clubs/{club_id}` | Вступление в клуб (`302`). `Workouts.joinClub`. |
| `POST /clubs/{club_id}/members/{member_id}` | Form: `_method=delete`, `authenticity_token`; `Origin`, `Referer: /clubs/{club_id}` | Выход из клуба (`302`). `Workouts.leaveClub`. |
| `GET /clubs/{club_id}/leaderboard` | Query: `week_offset=1`, `per_page`, `sort_by`; `X-Requested-With`, `Accept: text/javascript,...`, `Referer: /clubs/{club_id}` | Лидерборд клуба за текущую или прошлую неделю. `Workouts.clubLeaderboard`. |
| `GET /clubs/{club_id}/recent_activity` | Десктопный `User-Agent`, `Referer` (далее пагинация через `GET /dashboard/feed?feed_type=club&...`) | Лента тренировок участников клуба. `Workouts.clubRecentActivities`. |
| `GET /clubs/{club_id}/discussion` | Десктопный `User-Agent`, `Referer` | Первая страница обсуждений/постов клуба. `Workouts.clubPosts`. |
| `GET /clubs/{club_id}/post_feed` | Query: `feed_type=club_posts`, `athlete_id`, `club_id`, `before`, `cursor`; `X-Requested-With`, `Accept: application/json,...` | Пагинация постов клуба. `Workouts.clubPosts`. |
| `POST /api/next/data/clubs/{club_id}/check-admin-status` | JSON `{"clubId":"..."}`; десктопный `User-Agent`, `X-CSRF-Token`, `X-Requested-With`, `Origin`, `Referer` | Проверяет права администратора в клубе (`userCanManageClub`). `Workouts.clubAdminStatus`. |
| `POST /clubs/{club_id}/posts` | JSON `{title, text, author, photos, default_photo_id, allow_comments, announcement, shared_contents}`; `X-CSRF-Token`, `X-Requested-With`, `Origin`, `Referer: .../posts/new` | Создаёт пост в клубе. `Workouts.createClubPost`. |
| `GET /clubs/{club_id}/posts/{post_id}` | Десктопный `User-Agent` | Детали поста клуба и комментарии. `Workouts.clubPostDetail`. |
| `DELETE /posts/{post_id}` | `X-CSRF-Token`, `X-Requested-With`, `Origin`, `Referer` | Удаляет пост клуба. `Workouts.deleteClubPost`. |
| `POST /feed/post/{post_id}/kudo` | Пустой POST с `X-CSRF-Token`, `X-Requested-With`, `Origin`, `Referer` | Лайк поста в клубе. `Workouts.kudoClubPost`. |
| `POST /feed/post/{post_id}/comment` | JSON `{"comment":"..."}`; `X-CSRF-Token`, `X-Requested-With`, `Origin`, `Referer` | Комментарий к посту в клубе. `Workouts.commentClubPost`. |

### 7. Челленджи (`Workouts.kt`, `Challenges.kt`)

| Метод и URL | Как слать | Что делает и где используется |
| --- | --- | --- |
| `GET /challenges` | Десктопный `User-Agent` | Получение `csrf-token` галереи челленджей. `Workouts.challenges` / `challengeLeaderboard`. |
| `GET /frontend/challenges` | Query: опционально `filters[]=sport_run` и т.д.; `X-CSRF-Token`, `X-Requested-With`, `Referer: /challenges` | JSON со списком челленджей (`promotedChallenge`, `challenges`, `gallerySections`). `Workouts.challenges`. |
| `GET /challenges/{challenge_slug}` | Десктопный `User-Agent`, `Referer: /challenges` | Страница челленджа (клубы, страна, контекст лидерборда). `Workouts.challengeContext`. |
| `POST /frontend/challenges/{challenge_id}/join` и `.../leave` | Пустой POST с `X-CSRF-Token`, `X-Requested-With`, `Origin`, `Referer: /challenges` | Присоединение / выход из челленджа. `Workouts.toggleChallenge`. |
| `GET /frontend/challenges/{challenge_id}/leaderboard` | Query: `category=gender|following|club|country`, `sub_category=...`, `limit=20`, опционально `after_athlete_id`, `after_rank`, `after_value`; `X-CSRF-Token`, `X-Requested-With` | Лидерборд челленджа с курсорной пагинацией. `Workouts.challengeLeaderboard`. |

### 8. Сегменты, маршруты, карты, Flyby и медиа CDN (`Workouts.kt`, `ActivityApi.kt`, `Explore.kt`, `Segments.kt`, `Flyby.kt`, `VideoPage.kt`)

| Метод и URL | Как слать | Что делает и где используется |
| --- | --- | --- |
| `GET /maps` | Десктопный `User-Agent`, `Accept: text/html` | Стартовая точка карты и `csrf-token`. `Workouts.maps`. |
| `POST /api/next/data/maps/suggested-routes-by-source-geo` | JSON `{args: {prefs: {routeTypes, excludeGeneratedRoutes}, source: {boundingBoxWithPoint}}, first: 15}`; `X-CSRF-Token`, `X-Requested-With`, `Origin`, `Referer: /maps` | Поиск рекомендованных маршрутов в области карты. `Workouts.routes`. |
| `GET /athlete/routes` | Десктопный `User-Agent` | Страница сохранённых маршрутов (`csrf-token`). `Workouts.routeActions`. |
| `POST /api/next/data/routes/my-routes` | JSON `{after, pageSize, resolutions, searchArgs}`; `X-CSRF-Token`, `X-Requested-With`, `Origin`, `Referer: /athlete/routes` | Список маршрутов атлета с фильтрацией и поиском. `Workouts.savedRoutes`. |
| `GET /routes/{route_id}/export_gpx` | Десктопный `User-Agent`, `Referer: /routes/{route_id}` | Экспорт GPX-файла маршрута. `Workouts.routeGpx`. |
| `GET /athlete/segments/{starred\|created\|hidden}` | Query: опционально `page={n}`; десктопный `User-Agent`, `Accept-Language: en-US` | Страницы сохранённых/созданных/скрытых сегментов. `Workouts.savedSegments`. |
| `GET /segments/{segment_id}` | Десктопный `User-Agent`, `Accept-Language: en-US`, `Accept: text/html` | Страница сегмента: метрики, координаты линии, личный рекорд. `Workouts.segmentOverview`, `Workouts.mapSegment`. |
| `GET /frontend/segments/{segment_id}/leaderboard` | Query: `filter_type=all|my_results`, `gender=overall|male|female`, `page`, `per_page`; `X-CSRF-Token`, `X-Requested-With`, `Accept: application/json`, `Referer: /segments/{segment_id}` | Таблица лидеров и личных результатов сегмента. `Workouts.leaderboardBody`. |
| `GET /segments/{segment_id}/leaderboard` | Query: `filter=my_results&gender=all&page={n}&per_page=10&viewer_context=true`; десктопный `User-Agent`, `X-Requested-With`, `X-CSRF-Token` | Fallback личных попыток сегмента для неподписчиков. `Workouts.activityResults`. |
| `GET /segments/new?id={activity_id}` | Cookie сессии | HTML-страница создания сегмента с начальным диапазоном. `ActivityApi.loadCreateSegment`. |
| `POST /api/next/data/segments/check-segments` | JSON `{"checkSegmentParams":{"identifier":activityId,"startIndex":s,"endIndex":e,"useActivityId":true}}`; `X-CSRF-Token`, `X-Requested-With`, `Origin`, `Referer` | Проверка существования похожих сегментов. `ActivityApi.checkSegments`. |
| `POST /api/next/data/segments/create-segment` | JSON `{"newSegmentParams":[{"activityId","name","startIndex","endIndex","restrictedToAthleteId"}]}`; `X-CSRF-Token`, `X-Requested-With`, `Origin`, `Referer` | Создание нового сегмента из трека тренировки. `ActivityApi.createSegment`. |
| `POST /api/next/data/segments/starred` | Пустой POST (список избранных ID) или JSON `{"segmentId":id,"star":bool}`; `X-CSRF-Token`, `X-Requested-With`, `Origin`, `Referer: /maps` | Получение списка избранных сегментов и переключение звезды. `Workouts.starredSegments`, `Workouts.setStarred`. |
| `GET https://cdn-1.strava.com/tiles/segments/{owner}/{z}/{x}/{y}` | Query: `overall=true`, `sport_types=Run|Ride`, `top_10=true` и др.; cookie сессии | MVT-тайлы линий сегментов на карте. `Workouts.segmentTile`. |
| `GET https://content-a.strava.com/identified/globalheat/all/grayscale/{z}/{x}/{y}@2x.png` | Query: `v=20&missing=empty`; cookie сессии | Растровые тайлы глобальной тепловой карты (heatmap). `Workouts.heatTile`. |
| `GET https://nene.strava.com/flyby/matches/{activity_id}` | `Origin`, `Referer: https://www.strava.com/flyby/`, cookie сессии | Список пересечений (участников Flyby) для тренировки. `Workouts.flybyMatches`. |
| `GET https://nene.strava.com/flyby/stream_compare/{activity_id}/{other_activity_id}` | `Origin`, `Referer: https://www.strava.com/flyby/`, cookie сессии | Посекундные треки и таблица сопоставления времени Flyby. `Workouts.flybyTrack`. |
| `GET https://d3o5xota0a1fcr.cloudfront.net/v6/maps/{hash}` | Чистый `GET` без cookies и заголовков Strava | Статические PNG/JPEG превью карт тренировок и маршрутов. `Workouts.map`. |
| `GET https://d35tn3x5zm6xrc.cloudfront.net/{video_hash}/hls/.../*.m3u8` (+ `.ts`) и `https://stream.mux.com/{id}.m3u8` | Чистый `GET` | HLS-потоки видео в тренировках и постах (`VideoPage.kt`, `Feed.kt`). |
| `GET https://dgtzuqphqg23d.cloudfront.net/...`, `dgalywyr863hv.cloudfront.net/...`, `d3nn82uaxijpm6.cloudfront.net/...`, `phoots.strava.com/...`, `sport-image.strava.com/...` | Чистый `GET` | Фото тренировок, аватары, бейджи челленджей и иконки (разрешены в `Photo.allowed` / `Workouts.thumbnail`). |
