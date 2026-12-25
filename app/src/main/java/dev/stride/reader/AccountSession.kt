package dev.stride.reader

import android.content.Context
import androidx.compose.runtime.staticCompositionLocalOf
import dev.stride.reader.activity.ActivityApi
import dev.stride.reader.activity.ActivityStore
import dev.stride.reader.activity.ActivityTable
import dev.stride.reader.activity.MemoryActivityTable
import dev.stride.reader.activity.SqliteActivityTable
import dev.stride.reader.feed.FeedCache
import dev.stride.reader.feed.FeedStore
import dev.stride.reader.map.MapPopupApi
import dev.stride.reader.settings.FavoriteSports
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import okhttp3.OkHttpClient
import java.io.File

/**
 * Everything that belongs to one signed-in account: the client with its page token, the requests, the feeds and
 * the caches in memory. Another sign-in gets a new object, so nothing has to be cleaned field by field.
 * Tests build one with their own cookies and [http].
 */
internal class AccountSession(
    val cookies: SessionCookies = CookieStore(),
    signIn: SignIn = SignIn(),
    table: ActivityTable = MemoryActivityTable(),
    cache: FeedCache? = null,
    http: OkHttpClient? = null
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val refusals = MutableStateFlow(0)
    // Grows when Strava does not accept the session and it could not be renewed. The owner of the screens
    // watches it, so requests and screens need not pass a callback around.
    val expired: StateFlow<Int> = refusals.asStateFlow()

    val client = StravaClient(cookies, signIn, http) { refusals.update { it + 1 } }
    // Facts about activities on disk, see docs/activity-store.md.
    val facts = ActivityStore(cookies, table)
    val avatars = Avatars(client)

    val athletes = AthleteApi(client, facts)
    val clubs = ClubApi(client, facts)
    val challenges = ChallengeApi(client)
    val segments = SegmentApi(client)
    val routes = RouteApi(client)
    val social = SocialApi(client)
    val maps = MapApi(client)
    val flyby = FlybyApi(client)
    val gear = GearApi(client)
    val settings = StravaSettingsApi(client, avatars)
    val activities = ActivityApi(client, facts, avatars, segments, flyby, settings)
    val mapCards = MapPopupApi(segments, activities)

    val feeds = FeedStore(scope, cache, session = cookies as? CookieStore, training = activities::training,
        year = activities::calendar, load = activities::feed)

    /** Removes what the account has left on the disk. */
    suspend fun forget() {
        feeds.forgetAll()
        facts.clear()
    }

    fun close() = scope.cancel()
}

// For screens deep inside, which know neither the timeline nor the session.
internal val LocalAccount = staticCompositionLocalOf<AccountSession> { error("No account") }

/** What the process has one of. Screens, probes and broadcasts of one process share it. */
internal class AppGraph private constructor(private val app: Context) {
    val signIn = SignIn()
    val cookies: StravaCookies
    private val table: ActivityTable
    // A choice for this phone, the same for every account.
    val sports = FavoriteSports.read(app)
    val vpn = VpnSettingsApi(app)

    init {
        vpn.attach()
        HttpTransport.configure(NetworkSettings(app).readConfig())
        HttpTransport.attachCache(app.cacheDir)
        cookies = StravaCookies(app)
        table = SqliteActivityTable(app)
    }

    @Volatile var account = open()
        private set

    private fun open() = AccountSession(cookies.store, signIn, table, FeedCache(File(app.cacheDir, "feed")))

    // The cookies decide whose session it is. Answers to the previous object end as StaleSession.
    fun renewAccount(): AccountSession {
        account.close()
        return open().also { account = it }
    }

    companion object {
        @Volatile private var graph: AppGraph? = null
        fun of(context: Context): AppGraph = graph ?: synchronized(this) {
            graph ?: AppGraph(context.applicationContext).also { graph = it }
        }
    }
}
