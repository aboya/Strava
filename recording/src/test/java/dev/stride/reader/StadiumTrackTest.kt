package dev.stride.reader

import dev.stride.reader.record.*
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.*
import org.junit.Test

/** Runs are made of a true path and phone-like position errors that last for tens of seconds. */
class StadiumTrackTest {
    private val lat0 = 34.99
    private val mx = 111_195.0 * cos(lat0 * PI / 180)
    private val angle = 1.27

    private class Step(val x: Double, val y: Double, val speed: Double)

    private val StadiumLane.radiusOfTheHalfCircles get() = type.innerRadius + outset

    private fun world(u: Double, v: Double, cx: Double = 60.0, cy: Double = -40.0) =
        cx + u * cos(angle) - v * sin(angle) to cy + u * sin(angle) + v * cos(angle)

    private fun lane(lane: StadiumLane, meters: Double, from: Double = 0.0, way: Int = 1, speed: (Double) -> Double = { 3.0 }): List<Step> {
        // The place on the lane is computed independently of the code under test.
        val half = lane.type.straight / 2
        val r = lane.radiusOfTheHalfCircles
        fun at(along: Double): Pair<Double, Double> {
            var s = along.mod(lane.lapMeters)
            if (s < 2 * half) return s - half to -r
            s -= 2 * half
            if (s < PI * r) return half + r * sin(s / r) to -r * cos(s / r)
            s -= PI * r
            if (s < 2 * half) return half - s to r
            s -= 2 * half
            return -half - r * sin(s / r) to r * cos(s / r)
        }
        val result = mutableListOf<Step>()
        var done = 0.0
        while (done < meters) {
            val (x, y) = at(from + way * done).let { world(it.first, it.second) }
            val v = speed(done)
            result += Step(x, y, v)
            done += v
        }
        return result
    }

    private fun line(fromX: Double, fromY: Double, toX: Double, toY: Double, speed: Double = 3.0): List<Step> {
        val n = (hypot(toX - fromX, toY - fromY) / speed).toInt()
        return (0 until n).map { Step(fromX + (toX - fromX) * it / n, fromY + (toY - fromY) * it / n, speed) }
    }

    private fun records(steps: List<Step>, error: Double, seed: Long, gyro: Double = 0.12): List<FitRecord> {
        val random = Random(seed)
        val keep = exp(-1 / 20.0)
        val kick = error * sqrt(1 - keep * keep)
        var ex = random.nextGaussian() * error
        var ey = random.nextGaussian() * error
        var distance = 0.0
        var last: FitRecord? = null
        return steps.mapIndexed { i, s ->
            ex = ex * keep + random.nextGaussian() * kick
            ey = ey * keep + random.nextGaussian() * kick
            val lat = lat0 + (s.y + ey) / 111_195.0
            val lon = 34.0 + (s.x + ex) / mx
            distance += last?.let { GeoMath.distanceMeters(it.lat, it.lon, lat, lon) } ?: 0.0
            FitRecord(1_000_000L + i * 1000L, lat, lon, null, distance, s.speed * 1.03 + random.nextGaussian() * gyro).also { last = it }
        }
    }

    private class Done(val file: List<FitRecord>, val status: StadiumStatus, val shown: List<Double>, val stages: List<StadiumStage>, val lapEnds: List<Double>)

    /** As a recording does it: a point at a time. [Done.file] is what the file gets, [Done.shown] the distance on the screen. */
    private fun run(records: List<FitRecord>, lane: StadiumLane, seed: List<FitRecord> = emptyList(),
                    change: Pair<Int, StadiumLane>? = null) = run(records, lane.lane, seed, change?.let { it.first to it.second.lane }, lane.type)

    private fun run(records: List<FitRecord>, lane: Int, seed: List<FitRecord> = emptyList(), change: Pair<Int, Int>? = null, loop: Loop): Done {
        val live = LiveSmoother(WorkoutSport.RUN).also { it.seed(seed) }
        val track = StadiumTrack(loop, lane).also { it.seed(seed) }
        val file = seed.toMutableList()
        val shown = mutableListOf<Double>()
        val stages = mutableListOf<StadiumStage>()
        fun take(result: LiveSmoother.Result) = result.finalized.forEach { (i, r) ->
            assertEquals(file[i].timestampMs, r.timestampMs)
            file[i] = r
        }
        for (r in records) {
            if (file.size == change?.first) track.change(change.second)
            file += r
            val result = track.update(live.add(r))
            assertEquals(file.size, result.points.size)
            take(result)
            shown += result.distanceMeters
            stages += track.status.stage
        }
        take(track.update(live.finish(), last = true))
        return Done(file, track.status, shown, stages, track.lapEnds())
    }

    private fun offsets(points: List<FitRecord>, lane: StadiumLane, cx: Double = 60.0, cy: Double = -40.0) = points.map {
        val x = (it.lon - 34.0) * mx - cx
        val y = (it.lat - lat0) * 111_195.0 - cy
        LaneShape(lane).locate(x * cos(angle) + y * sin(angle), -x * sin(angle) + y * cos(angle)).offset
    }

    private fun unevenness(points: List<FitRecord>): Double {
        val speeds = points.windowed(6).map { (it.last().distanceMeters - it.first().distanceMeters) / 5 }
        val mean = speeds.average()
        return sqrt(speeds.sumOf { (it - mean) * (it - mean) } / speeds.size)
    }

    @Test fun lapsGetTheLengthOfTheLaneAndAnEvenSpeed() {
        for (lane in listOf(StadiumLane(), StadiumLane(StadiumType.M400, 5), StadiumLane(StadiumType.M200, 4)))
            for (way in listOf(1, -1)) for (seed in 1L..3L) {
                val laps = 8.0
                val source = records(lane(lane, laps * lane.lapMeters, from = 130.0, way = way), 2.5, seed)
                val done = run(source, lane)
                val where = "$lane way $way seed $seed"
                assertEquals(where, StadiumStage.FIXED, done.status.stage)
                assertEquals(where, laps * lane.lapMeters, done.file.last().distanceMeters, 10.0)
                assertTrue("$where ${unevenness(done.file)}", unevenness(done.file) < 0.12)
                assertTrue(where, unevenness(source) > 0.25)
                assertTrue(where, offsets(done.file, lane).all { abs(it) < 5.0 })
                // The screen says while running what the file says after it.
                assertEquals(where, done.file.last().distanceMeters, done.shown.last(), 0.5)
            }
    }

    @Test fun theStadiumIsFoundWithinTheFirstLap() {
        val lane = StadiumLane()
        val done = run(records(lane(lane, 1200.0), 2.5, 5), lane)
        val found = done.stages.indexOfFirst { it != StadiumStage.SEARCHING } * 3.0
        val fixed = done.stages.indexOf(StadiumStage.FIXED) * 3.0
        assertTrue("$found", found in 230.0..330.0)
        assertTrue("$fixed", fixed in 390.0..440.0)
    }

    @Test fun theWayToTheStadiumAndBackIsLeftAsItWas() {
        val lane = StadiumLane()
        val r = lane.radiusOfTheHalfCircles
        val gate = world(-lane.type.straight / 2, -r)
        val road = line(gate.first - 700, gate.second + 500, gate.first, gate.second)
        val steps = road + lane(lane, 5 * lane.lapMeters) + road.reversed()
        val source = records(steps, 2.0, 3)
        val done = run(source, lane)
        val plain = LiveSmoother(WorkoutSport.RUN).let { live ->
            source.forEach { live.append(it) }
            smoothRecords(source, WorkoutSport.RUN)
        }
        val on = done.status.onLane.single()
        assertTrue("$on", abs(on.first - road.size) < 15 && abs(on.last - (steps.size - road.size)) < 15)
        for (i in done.file.indices) if (i !in on) assertTrue("$i",
            GeoMath.distanceMeters(plain[i].lat, plain[i].lon, done.file[i].lat, done.file[i].lon) < 1.0)
        assertEquals(2 * road.size * 3.0 + 5 * lane.lapMeters, done.file.last().distanceMeters, 45.0)
        done.file.zipWithNext { a, b -> assertTrue(b.distanceMeters >= a.distanceMeters - 0.01) }
    }

    @Test fun leavingInTheMiddleAndComingBackUsesTheSameLane() {
        val lane = StadiumLane()
        val out = world(-lane.type.straight / 2, -lane.radiusOfTheHalfCircles)
        val far = out.first + 150 to out.second - 260
        val steps = lane(lane, 3 * lane.lapMeters) + line(out.first, out.second, far.first, far.second) +
            line(far.first, far.second, out.first, out.second) + lane(lane, 3 * lane.lapMeters)
        val done = run(records(steps, 2.0, 9), lane)
        assertEquals(2, done.status.onLane.size)
        val outside = done.status.onLane[1].first - done.status.onLane[0].last
        assertTrue("$outside", outside in 170..205)
        // The turning point is still where the runner was.
        val turn = steps.indices.maxBy { hypot(steps[it].x - out.first, steps[it].y - out.second) }
        assertTrue(abs(offsets(listOf(done.file[turn]), lane).single()) > 200)
    }

    // Seen on a real run: 6.5 m further out than lane 1, the oval held on to one bend and lost the other.
    @Test fun aRunInAnotherLaneStillPutsTheStadiumInItsPlace() {
        val chosen = StadiumLane(StadiumType.M400, 1)
        for (real in listOf(4, 7, 9)) for (seed in 1L..3L) {
            val done = run(records(lane(StadiumLane(StadiumType.M400, real), 6 * StadiumLane(StadiumType.M400, real).lapMeters), 2.5, seed), chosen)
            val where = "lane $real seed $seed"
            assertEquals(where, StadiumStage.FIXED, done.status.stage)
            assertEquals(where, 1, done.status.onLane.size)
            assertEquals(where, StadiumLane(StadiumType.M400, real).outset - chosen.outset, done.status.outsideM, 2.0)
            assertEquals(where, 6 * 400.0, done.file.last().distanceMeters, 12.0)
            assertTrue(where, offsets(done.file, chosen).all { abs(it) < 5.0 })
        }
    }

    private fun shaped(lane: StadiumLane, meters: Double, from: Double = 0.0): List<Step> =
        generateSequence(0.0) { it + 3 }.takeWhile { it < meters }.map { done ->
            LaneShape(lane).place(from + done).let { (u, v) -> world(u, v) }.let { (x, y) -> Step(x, y, 3.0) }
        }.toList()

    @Test fun everyStadiumHoldsARun() {
        for (type in StadiumType.entries) for (seed in 1L..2L) {
            val lane = StadiumLane(type, 2)
            val done = run(records(shaped(lane, 5 * lane.lapMeters, 40.0), 2.0, seed), lane)
            assertEquals("$type $seed", StadiumStage.FIXED, done.status.stage)
            assertEquals("$type $seed", 5 * lane.lapMeters, done.file.last().distanceMeters, 10.0)
        }
    }

    // A change moves the track to the new lane at once and counts by it, whether the runner has moved with it or the
    // lane was wrong from the start. The laps still end where they did.
    @Test fun theLaneIsChangedOnTheRun() {
        for (type in listOf(StadiumType.M400, StadiumType.M400D51)) for (moves in listOf(true, false)) for (seed in 1L..3L) {
            val one = StadiumLane(type, 1)
            val six = StadiumLane(type, 6)
            // Two laps and a half in lane 1, at the same place over to lane 6, two laps and a half more.
            val first = shaped(if (moves) one else six, 2.5 * (if (moves) one else six).lapMeters)
            val steps = first + shaped(six, 2.5 * six.lapMeters, six.lapMeters / 2)
            val done = run(records(steps, 2.0, seed), one, change = first.size to six)
            val where = "$type moves $moves seed $seed"
            assertEquals(where, StadiumStage.FIXED, done.status.stage)
            assertEquals(where, 1, done.status.onLane.size)
            assertEquals(where, 5.0, done.status.laps, 0.05)
            assertEquals(where, 0.0, done.status.outsideM, 2.0)
            assertEquals(where, 2.5 * one.lapMeters + 2.5 * six.lapMeters, done.file.last().distanceMeters, 15.0)
            fun offset(i: Int, lane: StadiumLane) = done.file[i].let {
                val x = (it.lon - 34.0) * mx - 60.0
                val y = (it.lat - lat0) * 111_195.0 + 40.0
                LaneShape(lane).locate(x * cos(angle) + y * sin(angle), -x * sin(angle) + y * cos(angle)).offset
            }
            val across = offset(first.size, one) - offset(first.size - 1, one)
            assertEquals(where, six.outset - one.outset, across, 1.0)
            val laps = (listOf(0.0) + done.lapEnds).zipWithNext { a, b -> b - a }
            assertTrue("$where $laps", laps.size in 4..5)
            assertEquals(where, one.lapMeters, laps[0], 0.5)
            assertEquals(where, (one.lapMeters + six.lapMeters) / 2, laps[2], 6.0)
            assertEquals(where, six.lapMeters, laps[3], 0.5)
        }
    }

    @Test fun theLaneIsChangedBeforeTheStadiumIsFound() {
        val one = StadiumLane()
        val six = StadiumLane(StadiumType.M400, 6)
        for (moves in listOf(true, false)) for (seed in 1L..3L) {
            val real = if (moves) one else six
            val first = shaped(real, 0.3 * real.lapMeters)
            val done = run(records(first + shaped(six, 3.7 * six.lapMeters, 0.3 * six.lapMeters), 1.5, seed), one, change = first.size to six)
            assertEquals("$moves $seed", StadiumStage.FIXED, done.status.stage)
            assertEquals("$moves $seed", 4.0, done.status.laps, 0.06)
        }
    }

    // A watch lets the ends of the laps wander around the stadium. Here 25 laps in a row, with stops, a footpod that
    // is 3% wrong and positions that are off for a while, must end where the first one did: on the map to the meter,
    // and by the runner's true place without moving away.
    @Test fun lapsEndAtTheSamePlaceFromTheFirstToTheLast() {
        val lane = StadiumLane()
        for (way in listOf(1, -1)) for (seed in 1L..3L) {
            val steps = lane(lane, 25.4 * lane.lapMeters, from = 70.0, way = way)
            val source = records(steps, 2.5, seed).mapIndexed { i, r -> r.copy(timestampMs = r.timestampMs + i / 700 * 60_000L) }
            val track = StadiumTrack(lane)
            val live = LiveSmoother(WorkoutSport.RUN)
            val file = mutableListOf<FitRecord>()
            fun take(result: LiveSmoother.Result) = result.finalized.forEach { (i, r) -> file[i] = r }
            for (r in source) {
                file += r
                take(track.update(live.add(r)))
            }
            take(track.update(live.finish(), last = true))
            // Half a lap, a lap and four of them.
            for (every in listOf(200.0, null, 1600.0)) {
                val where = "way $way seed $seed every $every"
                val length = every ?: lane.lapMeters
                val ends = track.lapEnds(every)
                assertEquals(where, (25.4 * lane.lapMeters / length).toInt(), ends.size)
                val points = ends.map { end ->
                    val i = file.indexOfFirst { it.distanceMeters >= end }
                    val share = (end - file[i - 1].distanceMeters) / (file[i].distanceMeters - file[i - 1].distanceMeters)
                    val lat = file[i - 1].lat + (file[i].lat - file[i - 1].lat) * share
                    val lon = file[i - 1].lon + (file[i].lon - file[i - 1].lon) * share
                    Triple(lat, lon, 3.0 * (i - 1 + share))
                }
                // With half laps every second end is at the same place.
                val same = if (every == 200.0) 2 else 1
                for (k in points.indices) {
                    val apart = GeoMath.distanceMeters(points[k].first, points[k].second, points[k % same].first, points[k % same].second)
                    // During a stop the positions go on a little while the distance stands.
                    val stop = listOf(k, k % same).any { abs((points[it].third / 3 + 350).mod(700.0) - 350) < 8 }
                    assertTrue("$where $k $apart", apart < if (stop) 8.0 else 1.0)
                }
                val errors = points.mapIndexed { k, p -> p.third - (k + 1) * length }
                assertTrue("$where $errors", errors.max() - errors.min() < 16)
                val part = errors.size / 3
                if (part >= 5) assertEquals(where, errors.take(part).average(), errors.takeLast(part).average(), 4.0)
            }
        }
    }

    // Away from the stadium the laps go on by their length, and at the stadium they end at one place again.
    @Test fun lapsGoOnAwayFromTheStadium() {
        val lane = StadiumLane()
        val gate = lane(lane, 1.0).first()
        val road = line(gate.x - 1000, gate.y + 700, gate.x, gate.y)
        val done = run(records(road + lane(lane, 5 * lane.lapMeters) + road.reversed(), 1.5, 3), lane)
        val laps = (listOf(0.0) + done.lapEnds).zipWithNext { a, b -> b - a }
        assertEquals("$laps", 11, laps.size)
        assertTrue("$laps", laps.all { abs(it - 400) < 6 })
        val on = done.status.onLane.single()
        val places = done.lapEnds.filter { it > done.file[on.first].distanceMeters && it < done.file[on.last].distanceMeters }
            .map { end -> done.file.first { it.distanceMeters >= end } }
        assertTrue(places.size >= 4)
        // To the next point.
        for (p in places) assertTrue(GeoMath.distanceMeters(p.lat, p.lon, places[0].lat, places[0].lon) < 4)
        // No stadium at all.
        assertEquals(listOf(400.0, 800.0, 1200.0), run(records(road, 1.5, 3), lane).lapEnds.map { it.roundToInt().toDouble() })
    }

    // Seen on two real runs: streets went around like a stadium for 250 m.
    @Test fun aBendLikeThatOfAStadiumIsGivenBack() {
        val lane = StadiumLane()
        val start = world(-lane.type.straight / 2, -lane.radiusOfTheHalfCircles)
        val part = lane(lane, 290.0)
        val away = part.last()
        val steps = line(start.first - 900, start.second + 700, start.first, start.second) + part +
            line(away.x, away.y, away.x + 900, away.y - 900)
        for (seed in 1L..5L) {
            val source = records(steps, 1.5, seed)
            val done = run(source, lane)
            assertTrue("$seed", StadiumStage.FITTING in done.stages)
            assertEquals("$seed", StadiumStage.SEARCHING, done.status.stage)
            val plain = smoothRecords(source, WorkoutSport.RUN)
            for (i in plain.indices) assertTrue("$seed $i",
                GeoMath.distanceMeters(plain[i].lat, plain[i].lon, done.file[i].lat, done.file[i].lon) < 1.0)
            assertEquals(plain.last().distanceMeters, done.file.last().distanceMeters, 10.0)
        }
    }

    // The first lap is cut short, the stadium is found in the second go and the first one is laid on it as well.
    @Test fun aLapLeftEarlyIsLaidOnTheLaneLater() {
        val lane = StadiumLane()
        val gate = lane(lane, 300.0).last()
        val far = gate.x + 200 to gate.y + 250
        val steps = lane(lane, 300.0) + line(gate.x, gate.y, far.first, far.second) + line(far.first, far.second, gate.x, gate.y) +
            lane(lane, 1200.0, from = 300.0)
        val done = run(records(steps, 1.5, 7), lane)
        assertEquals(StadiumStage.FIXED, done.status.stage)
        assertEquals(2, done.status.onLane.size)
        assertEquals(0, done.status.onLane.first().first)
    }

    @Test fun roadsAreNotAStadium() {
        val straight = line(0.0, 0.0, 3000.0, 400.0)
        val there = line(0.0, 0.0, 600.0, 0.0)
        val block = (0 until 5).flatMap { line(0.0, 0.0, 130.0, 0.0) + line(130.0, 0.0, 130.0, 90.0) + line(130.0, 90.0, 0.0, 90.0) + line(0.0, 90.0, 0.0, 0.0) }
        for ((name, steps) in listOf("straight" to straight, "back" to there + there.reversed(), "block" to block)) {
            val source = records(steps, 2.0, 4)
            val done = run(source, StadiumLane())
            assertEquals(name, StadiumStage.SEARCHING, done.status.stage)
            val plain = smoothRecords(source, WorkoutSport.RUN)
            assertEquals(name, plain.last().distanceMeters, done.file.last().distanceMeters, plain.last().distanceMeters * 0.005)
        }
    }

    // 400 m fast, 200 m slow: the smoothing must not wash the intervals out.
    @Test fun intervalsStayVisible() {
        val lane = StadiumLane()
        val source = records(lane(lane, 4800.0) { if (it % 600 < 400) 4.5 else 2.2 }, 2.5, 6)
        val done = run(source, lane)
        val speeds = done.file.drop(1).map { it.speedMps }.sorted()
        assertEquals(2.2, speeds[speeds.size / 10], 0.25)
        assertEquals(4.5, speeds[speeds.size * 9 / 10], 0.25)
        assertEquals(4800.0, done.file.last().distanceMeters, 12.0)
    }

    @Test fun aRestOnTheTrackAddsNothing() {
        val lane = StadiumLane()
        val source = records(lane(lane, 2400.0), 2.0, 8)
        // The filter gives no points of somebody standing.
        val rested = source.mapIndexed { i, r -> if (i < 400) r else r.copy(timestampMs = r.timestampMs + 90_000) }
        assertEquals(2400.0, run(rested, lane).file.last().distanceMeters, 15.0)
    }

    // The process was killed in the fourth lap: the file is all that is left of the stadium.
    @Test fun aContinuedRecordingFindsTheStadiumAgain() {
        val lane = StadiumLane()
        val source = records(lane(lane, 8 * lane.lapMeters), 2.0, 2)
        val first = run(source.take(500), lane).file
        val offset = first.last().distanceMeters - source[499].distanceMeters
        val done = run(source.drop(500).map { it.copy(distanceMeters = it.distanceMeters + offset) }, lane, first)
        assertEquals(StadiumStage.FIXED, done.status.stage)
        assertEquals(500, done.status.onLane.single().first)
        assertEquals(first, done.file.take(500))
        assertEquals(8 * lane.lapMeters, done.file.last().distanceMeters, 15.0)
    }

    // The points put the stadium a little beside and turned. The map corrects that and nothing else.
    @Test fun theMapMovesTheLaneButNotTheDistance() {
        val lane = StadiumLane(StadiumType.M200, 4)
        val gate = lane(lane, 1.0)[0]
        val road = line(gate.x - 300, gate.y - 200, gate.x, gate.y)
        val source = records(road + lane(lane, 6 * lane.lapMeters) + road.reversed(), 1.5, 8)
        fun run(place: ((StadiumPlace) -> StadiumPlace)?): Triple<List<FitRecord>, StadiumTrack, List<FitRecord>> {
            val live = LiveSmoother(WorkoutSport.RUN)
            val track = StadiumTrack(lane)
            val file = mutableListOf<FitRecord>()
            var asked = false
            var shown = emptyList<FitRecord>()
            fun take(result: LiveSmoother.Result) {
                result.finalized.forEach { (i, r) -> file[i] = r }
                shown = result.points
            }
            for (r in source) {
                file += r
                take(track.update(live.add(r)))
                val found = track.place
                if (found != null && !asked && place != null) {
                    asked = true
                    track.putOn(place(found))
                }
            }
            take(track.update(live.finish(), last = true))
            return Triple(file, track, shown)
        }
        val (plain, before) = run(null)
        val (file, track, shown) = run { found ->
            assertEquals(2 * (lane.type.straight / 2 + lane.type.innerRadius + lane.outset), found.length, 0.1)
            // From the other end of the stadium.
            StadiumPlace(lat0 - 40.0 / 111_195.0, 34.0 + 60.0 / mx, angle + PI, 80.0, 36.0)
        }
        assertFalse(before.status.mapped)
        assertTrue(track.status.mapped)
        assertEquals(plain.size, file.size)
        for (i in file.indices) {
            assertEquals(plain[i].distanceMeters, file[i].distanceMeters, 1e-6)
            // The file has what the screen shows.
            assertEquals(shown[i].lat, file[i].lat, 1e-7)
            assertEquals(shown[i].lon, file[i].lon, 1e-7)
        }
        assertEquals(before.lapEnds(), track.lapEnds())
        val on = track.status.onLane.single()
        assertTrue(offsets(file.subList(on.first + 5, on.last - 4), lane).all { abs(it) < 0.05 })
        assertTrue(offsets(plain.subList(on.first + 5, on.last - 4), lane).maxOf { abs(it) } > 0.2)
        // The road stays, and there is no jump where it meets the lane.
        assertEquals(plain[on.first - 20], file[on.first - 20])
        assertEquals(plain.last(), file.last())
        for (i in 1 until file.size) assertTrue(GeoMath.distanceMeters(file[i - 1].lat, file[i - 1].lon, file[i].lat, file[i].lon) < 6)
    }
}
