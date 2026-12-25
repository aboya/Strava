package dev.stride.reader

import com.vpncore.catalog.VpnKind
import com.vpncore.catalog.VpnSettings
import dev.stride.reader.activity.ActivityApi
import dev.stride.reader.activity.ActivityReportParser
import dev.stride.reader.activity.CreateSegmentData
import dev.stride.reader.activity.ManualWorkoutDraft
import dev.stride.reader.activity.ManualWorkoutException
import dev.stride.reader.activity.ManualWorkoutForm
import dev.stride.reader.activity.MapVisibilityData
import dev.stride.reader.activity.ReportAnswer
import dev.stride.reader.activity.ReportChoice
import dev.stride.reader.activity.ReportPrompt
import dev.stride.reader.activity.ReportQuestion
import dev.stride.reader.activity.SegmentCheckResult
import dev.stride.reader.activity.TruncateLoadData
import java.io.File

// What the screens ask of Strava. The APIs implement it; a state holder takes the interface, so that a test
// or a probe can give its own.

interface DetailRequests {
    suspend fun details(item: Workout): ActivityPage
    suspend fun profile(item: Workout, headers: StreamHeaders?, keepStreams: Boolean = false): Profile?
    suspend fun lapData(details: ActivityPage): String
    suspend fun route(item: Workout, headers: StreamHeaders?): Route?
    suspend fun bestEfforts(details: ActivityPage): List<ResultRow>
}

// The owner's requests on an activity page. Tests give their own.
interface WorkoutRequests {
    suspend fun activityGpx(page: ActivityPage): ActivityGpx
    suspend fun swapElevationStream(activityId: ActivityId, fromSource: String, token: String?)
    suspend fun refreshAchievements(activityId: ActivityId, token: String?)
    suspend fun deleteActivity(activityId: ActivityId, token: String?)
}

interface WorkoutEditRequests {
    suspend fun editor(item: Workout): EditForm
    suspend fun save(item: Workout, form: EditForm, changes: Changes)
}

interface ReportRequests {
    suspend fun reportQuestions(activityId: ActivityId, csrfToken: String?): ReportPrompt
    suspend fun createAbuseReport(activityId: ActivityId, responses: List<ReportAnswer>, csrfToken: String?)
}

interface TrackEditRequests {
    suspend fun loadTruncate(item: Workout): TruncateLoadData
    suspend fun truncateActivity(activityId: ActivityId, token: String, csrf: String, startIndex: Int, endIndex: Int)
    suspend fun loadCreateSegment(item: Workout, existingCsrf: String?): CreateSegmentData
    suspend fun checkSegments(activityId: ActivityId, csrf: String, startIndex: Int, endIndex: Int): SegmentCheckResult
    suspend fun createSegment(activityId: ActivityId, csrf: String, name: String, startIndex: Int, endIndex: Int,
        restrictedToAthleteId: String?): String?
    suspend fun loadMapVisibility(activityId: ActivityId): MapVisibilityData
    suspend fun saveMapVisibility(activityId: ActivityId, csrf: String, subStreams: List<IntRange>, length: Int)
}

interface ManualWorkoutRequests {
    suspend fun manualWorkoutForm(): ManualWorkoutForm
    suspend fun createManualWorkout(form: ManualWorkoutForm, draft: ManualWorkoutDraft): String
}

// The settings requests an account page makes. Tests give their own.
interface AccountSettingsRequests {
    suspend fun loadAll(): StravaSettingsSnapshot
    suspend fun loadProfile(): ProfileSettingsData
    suspend fun updateAthlete(athleteId: String, csrfToken: String, refererPath: String, fields: Map<String, Any?>)
    suspend fun updateAthleteSettings(csrfToken: String, path: String = "/athlete_settings", settings: Map<String, Any?>)
    suspend fun removeAvatar(athleteId: String, formToken: String?, csrfToken: String): ProfileSettingsData
}

// The requests of the hidden addresses and of the place search. Tests give their own.
interface AddressRequests {
    suspend fun loadHideAddress(path: String): HideAddressData
    suspend fun searchLocations(query: String, nearLat: Double? = null, nearLng: Double? = null,
        refererPath: String = "/settings/profile"): List<LocationSuggestion>
    suspend fun createPrivateLocation(csrfToken: String, path: String, radiusMeters: Int, lat: Double, lng: Double, address: String)
    suspend fun deletePrivateLocation(csrfToken: String, deletePath: String)
    suspend fun regeneratePrivateLocation(csrfToken: String, regeneratePath: String)
}

interface GearRequests {
    suspend fun load(): GearData
    suspend fun createBike(csrf: String, draft: BikeDraft)
    suspend fun setBikeRetired(csrf: String, bikeId: String, retire: Boolean)
    suspend fun deleteBike(csrf: String, bikeId: String)
    suspend fun createShoe(athleteId: String, csrf: String, draft: ShoeDraft)
    suspend fun updateShoe(athleteId: String, csrf: String, shoeId: String, draft: ShoeDraft)
    suspend fun setShoeRetired(athleteId: String, csrf: String, shoeId: String, retire: Boolean)
    suspend fun deleteShoe(athleteId: String, csrf: String, shoeId: String)
}

// The club requests a club page makes. Tests and probes give their own.
interface ClubRequests {
    suspend fun detail(clubPath: String, fallbackId: String = clubPath): ClubDetail
    suspend fun adminStatus(clubId: String): Boolean
    suspend fun leaderboard(clubId: String, lastWeek: Boolean, sortBy: String? = null, perPage: Int? = null): List<ClubLeaderboardEntry>
    suspend fun recentActivities(clubId: String, cursor: Cursor? = null): Feed
    suspend fun posts(clubId: String, cursor: Cursor? = null, athleteId: String? = null): ClubPostsPage
    suspend fun kudoPost(postId: String, clubId: String)
}

interface ClubsRequests {
    suspend fun myClubs(): List<ClubSummary>
    suspend fun search(text: String, countryQuery: String, sport: ClubSport, page: Int = 1): ClubSearchPage
    suspend fun join(clubId: ClubId)
    suspend fun leave(clubId: ClubId, athleteId: AthleteId)
    suspend fun detail(clubPath: String, fallbackId: String): ClubDetail
}

// The requests of one club post. Tests give their own.
interface ClubPostRequests {
    suspend fun postDetail(clubId: String, post: ClubPost): ClubPost
    suspend fun kudoPost(postId: String, clubId: String)
    suspend fun commentPost(postId: String, clubId: String, text: String): Comment
    suspend fun deleteComment(commentId: String, clubId: String)
    suspend fun deletePost(postId: String, clubId: String)
    suspend fun createPost(clubId: String, clubName: String, clubAvatar: String?, title: String, body: String,
        photo: File?, athleteId: String?)
}

interface ChallengeRequests {
    suspend fun context(challenge: GalleryChallenge): ChallengeContext
    suspend fun leaderboard(challenge: GalleryChallenge, filter: LeaderboardFilter, gender: GenderFilter,
                            clubId: String?, countryIso3: String?, after: LeaderboardEntry?): ChallengeLeaderboardPage
}

interface ChallengeGalleryRequests {
    suspend fun challenges(sport: ChallengeSport): List<GalleryChallenge>
    suspend fun toggle(card: GalleryChallenge)
}

/** The VPN screen. [check] connects with settings that are not saved yet and throws when Strava does not answer. */
interface VpnRequests {
    suspend fun form(): VpnForm
    suspend fun save(enabled: Boolean, kind: VpnKind, settings: VpnSettings)
    suspend fun check(kind: VpnKind, settings: VpnSettings)
}
