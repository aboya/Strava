package dev.stride.reader

import dev.stride.reader.workout.DetailLoad
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class DetailLoadTest {
    private val item = Workout("7", "", "", "Бег", "", emptyList(), 0, 0)
    private val route = Route(listOf(listOf(MapPoint(.5, .5), MapPoint(.51, .51))))
    private val profile = parseProfile("""{"distance":[0,1000],"time":[0,320],"heartrate":[120,150]}""",
        keepStreams = true)!!

    private open inner class Source : DetailRequests {
        override suspend fun details(item: Workout) = ActivityPage(item, false)
        override suspend fun profile(item: Workout, headers: StreamHeaders?, keepStreams: Boolean): Profile? = profile
        override suspend fun route(item: Workout, headers: StreamHeaders?): Route? = throw AssertionError("Unexpected route")
        override suspend fun lapData(details: ActivityPage): String = throw AssertionError("Unexpected laps")
        override suspend fun bestEfforts(details: ActivityPage) = emptyList<ResultRow>()
    }

    @Test fun chartsAndKnownRouteArriveBeforePageAndKeepPageTotals() = runBlocking {
        val page = CompletableDeferred<ActivityPage>()
        var profiles = 0
        val load = DetailLoad(object : Source() {
            override suspend fun details(item: Workout) = page.await()
            override suspend fun profile(item: Workout, headers: StreamHeaders?, keepStreams: Boolean): Profile {
                profiles++
                assertTrue(keepStreams)
                return profile
            }
            override suspend fun route(item: Workout, headers: StreamHeaders?) = route
        })
        val job = launch { load.load(item.copy(mapUrl = "preview")) }
        withTimeout(5000) {
            while (load.measured == null || load.route == null) yield()
            assertNull(load.page)
            assertSame(profile, load.measured?.profile)
            assertSame(route, load.route)
            page.complete(ActivityPage(item.copy(metrics = listOf(Metric("В движении", "5:00"),
                Metric("Общее время", "6:00"))), false, StreamHeaders("synthetic"), hasRoute = true))
            job.join()
        }
        assertEquals(1, profiles)
        assertEquals(300.0, load.measured!!.profile!!.moving, 0.0)
        assertEquals(360.0, load.measured!!.profile!!.elapsed, 0.0)
        assertSame(profile.streams, load.measured!!.profile!!.streams)
    }

    @Test fun pageStartsLapsRouteAndEffortsWhileStreamsArePending() = runBlocking {
        val samples = CompletableDeferred<Profile>()
        val laps = CompletableDeferred<String>()
        val requested = CompletableDeferred<Unit>()
        val load = DetailLoad(object : Source() {
            override suspend fun details(item: Workout) = ActivityPage(item, false, showLaps = true, hasRoute = true)
            override suspend fun profile(item: Workout, headers: StreamHeaders?, keepStreams: Boolean) = samples.await()
            override suspend fun route(item: Workout, headers: StreamHeaders?) = route
            override suspend fun bestEfforts(details: ActivityPage) = throw IOException()
            override suspend fun lapData(details: ActivityPage): String {
                requested.complete(Unit)
                return laps.await()
            }
        })
        val job = launch { load.load(item) }
        withTimeout(5000) {
            requested.await()
            assertNotNull(load.page)
            assertNull(load.measured)
            assertTrue(load.best!!.isFailure)
            assertNotNull(load.route)
            samples.complete(profile)
            while (load.measured == null) yield()
            assertTrue(load.measured!!.splitsPending)
            laps.complete("""[{"start_index":0,"end_index":1,"distance":1000,"moving_time":320}]""")
            job.join()
        }
        assertFalse(load.measured!!.splitsPending)
        assertEquals(150, load.measured!!.device.single().pulse)
    }

    @Test fun failedPageDoesNotDiscardStreams() = runBlocking {
        val load = DetailLoad(object : Source() {
            override suspend fun details(item: Workout) = throw IOException()
        })
        load.load(item)
        assertTrue(load.failed)
        assertSame(profile, load.measured?.profile)
        assertFalse(load.measured!!.splitsPending)
    }

    @Test fun earlyRefusalRetriesWithPageHeadersAndFallsBackToLaps() = runBlocking {
        val page = CompletableDeferred<ActivityPage>()
        val calls = mutableListOf<StreamHeaders?>()
        val metadata = StreamHeaders("synthetic")
        val load = DetailLoad(object : Source() {
            override suspend fun details(item: Workout) = page.await()
            override suspend fun profile(item: Workout, headers: StreamHeaders?, keepStreams: Boolean): Profile? {
                calls.add(headers)
                page.complete(ActivityPage(item, false, metadata, showLaps = true))
                throw HttpFailure(403)
            }
            override suspend fun lapData(details: ActivityPage) = """[{"distance":1000,"moving_time":300}]"""
        })
        withTimeout(5000) { load.load(item) }
        assertEquals(listOf(null, metadata), calls)
        assertTrue(load.measured!!.profile!!.byLap)
        assertNull(load.measured!!.error)
    }
}
