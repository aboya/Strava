package dev.stride.reader

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal object SegmentApi {
    suspend fun leaderboard(page: ActivityPage, segment: Segment, filter: BoardFilter, index: Int): SegmentPage {
        val body = leaderboardBody(page, segment, filter, index)
        return withContext(Dispatchers.Default) { SegmentPage.parse(body, segment.meters, filter, index) }
    }

    suspend fun leaderboardBody(page: ActivityPage, segment: Segment, filter: BoardFilter, index: Int) =
        leaderboardBody(segment.id, filter, index, page.streams, withToken = false)

    suspend fun mapBoard(item: ExploreLine, filter: BoardFilter, index: Int) =
        board(item.id, item.meters, filter, index)

    // Leaderboards opened outside an activity page add the session token like the website does.
    suspend fun board(id: String, meters: Double?, filter: BoardFilter, index: Int): SegmentPage {
        val body = leaderboardBody(id, filter, index, null, withToken = true)
        return withContext(Dispatchers.Default) { SegmentPage.parse(body, meters, filter, index) }
    }

    private suspend fun leaderboardBody(id: String, filter: BoardFilter, index: Int,
                                        streams: StreamHeaders?, withToken: Boolean): String {
        val url = filter.url(id, index)
        return StravaClient.request(url) {
            if (withToken) Csrf.known?.read(this)
            desktop(english = true).xhr("application/json").from("$ORIGIN/segments/$id")
            streams?.applyTo(this)
        }
    }

    private suspend fun segmentHtml(id: String): String {
        StravaIds.check(id)
        return StravaClient.request("$ORIGIN/segments/$id") {
            desktop(english = true)
            header("Accept", "text/html")
        }
    }

    suspend fun overview(segment: Segment): SegmentOverview {
        val html = segmentHtml(segment.id)
        return withContext(Dispatchers.Default) { SegmentOverview.parse(html, segment) }
    }

    suspend fun mapSegment(id: String): MapSegment {
        val html = segmentHtml(id)
        return withContext(Dispatchers.Default) { MapSegment.parse(html, id) }
    }

    suspend fun personalPage(page: ActivityPage, segment: Segment, overview: SegmentOverview?, index: Int): SegmentPage {
        val data = if (overview?.subscriber == true) {
            leaderboard(page, overview.segment, BoardFilter.MINE, index)
        } else activityResults(page, segment, index)
        val viewer = overview?.viewer ?: page.workout.athleteId?.takeIf { page.workout.mine }
        require(data.rows.all { it.person == null || viewer == null || it.person.id == viewer })
        return data
    }

    private suspend fun activityResults(page: ActivityPage, segment: Segment, index: Int): SegmentPage {
        val url = "$ORIGIN/segments/${segment.id}/leaderboard?filter=my_results&gender=all&page=$index&per_page=10&viewer_context=true"
        val body = StravaClient.activityData(url, page.workout.activityId, page.streams)
        return withContext(Dispatchers.Default) { SegmentPage.parse(body, segment.meters, BoardFilter.MINE, index) }
    }

    // The website links to the effort when the leaderboard omits activity_id.
    suspend fun effortActivity(row: SegmentEffort): String {
        row.activityId?.let { return it }
        StravaIds.check(row.id)
        fun activity(path: String) = Regex("^/activities/([1-9][0-9]{0,19})(?:/|$)").find(path)?.groupValues?.get(1)
        val target = StravaClient.submit("$ORIGIN/segment_efforts/${row.id}") {
            desktop()
            header("Accept", "text/html")
        }.moved("segment.effort") { activity(it.encodedPath) != null }
        return requireNotNull(activity(target.encodedPath))
    }

    private suspend fun stars(json: String? = null): String = Csrf.withActions { form ->
        StravaClient.request("$ORIGIN/api/next/data/segments/starred") {
            form.read(this)
            desktop().from("$ORIGIN/maps", origin = true)
            if (json != null) postJson(json) else postEmpty()
        }
    }

    suspend fun starred() = starredIds(stars())

    suspend fun setStarred(id: SegmentId, star: Boolean) {
        check(stars(starBody(id.value, star)).isBlank())
    }

    suspend fun saved(tab: SegmentTab, page: Int): SegmentListPage {
        require(page > 0)
        val suffix = if (page == 1) "" else "?page=$page"
        val html = StravaClient.request("$ORIGIN/athlete/segments/${tab.path}$suffix") { desktop(english = true) }
        return withContext(Dispatchers.Default) { parseSegmentList(html, tab) }
    }
}
