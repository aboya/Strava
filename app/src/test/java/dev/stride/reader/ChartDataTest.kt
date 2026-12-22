package dev.stride.reader

import dev.stride.reader.workout.Backdrop
import dev.stride.reader.workout.Channel
import dev.stride.reader.workout.ChartBar
import dev.stride.reader.workout.ChartCursor
import dev.stride.reader.workout.ChartView
import dev.stride.reader.workout.Scale
import dev.stride.reader.workout.barAt
import dev.stride.reader.workout.barValue
import dev.stride.reader.workout.chartAxis
import dev.stride.reader.workout.chartViews
import dev.stride.reader.workout.effortAt
import dev.stride.reader.workout.heightAt
import dev.stride.reader.workout.kilometers
import dev.stride.reader.workout.mcpBackdrops
import dev.stride.reader.workout.splitChannels
import org.junit.Assert.*
import org.junit.Test

class ChartDataTest {
    @Test fun splitBarsCycleThroughAvailableMeasurementsForKilometersAndLaps() {
        val profile = sampleProfile()!!
        for (rows in listOf(profile.splits, sampleLaps(profile))) {
            assertEquals(listOf(Channel.PACE, Channel.POWER, Channel.HEART), splitChannels(rows))
            assertEquals(rows.map { it.pulse!!.toDouble() }, rows.map { it.barValue(Channel.HEART) })
        }
        val pulseOnly = Split(400.0, 240.0, null, 155)
        val powerOnly = pulseOnly.copy(pulse = null, power = 0.0)
        val neither = pulseOnly.copy(pulse = null)
        assertEquals(listOf(Channel.PACE, Channel.HEART), splitChannels(listOf(neither, pulseOnly)))
        assertEquals(listOf(Channel.PACE, Channel.POWER), splitChannels(listOf(powerOnly)))
        assertEquals(listOf(Channel.PACE), splitChannels(listOf(neither)))
        assertNull(neither.barValue(Channel.HEART))
    }

    @Test fun pulseAxisKeepsNarrowRangeReadableAndHandlesConstantData() {
        val scale = chartAxis(listOf(125.0, 130.0, 140.0), 133.0, Scale.PULSE)
        assertTrue(scale.from < 125 && scale.to > 140)
        assertTrue(scale.to - scale.from <= 24)
        assertEquals(3.0, scale.tick, .001)
        val constant = chartAxis(listOf(132.0), 132.0, Scale.PULSE)
        assertTrue(constant.from < 132 && constant.to > 132)
    }

    @Test fun heightsUseTheSelectedDistanceIndependentlyOfBarWidth() {
        val data = parseProfile("""{"distance":[0,600,1000,1300],"time":[0,180,300,360],
            "altitude":[80,110,130,100],"heartrate":[120,125,135,140]}""")!!
        assertEquals(95.0, data.heightAt(300.0)!!, .001)
        assertEquals(115.0, data.heightAt(1150.0)!!, .001)
        assertEquals(100.0, data.heightAt(data.distance)!!, .001)
        val pace = data.kilometers(true)
        assertEquals(300.0, pace.barAt(999.99)!!, .001)
        assertEquals(200.0, pace.barAt(1000.0)!!, .001)
        assertEquals(200.0, pace.barAt(1300.0)!!, .001)
        assertEquals(129.0, data.kilometers(false).barAt(400.0)!!, .001)
    }

    @Test fun lapsUseMidpointsForLinesAndReweightOverlappingKilometers() {
        val laps = parseLaps("""[
            {"distance":500,"moving_time":150,"avg_hr":125,"avg_grade":2.1},
            {"distance":1250,"moving_time":450,"avg_hr":140,"avg_grade":-2}
        ]""")!!
        assertEquals(10.5, laps.heightAt(500.0)!!, .001)
        assertEquals(.5, laps.heightAt(1000.0)!!, .001)
        assertEquals(-14.5, laps.heightAt(laps.distance)!!, .001)
        assertNull(laps.curves)
        assertEquals(330.0, laps.kilometers(true).barAt(750.0)!!, .001)
        assertEquals(360.0, laps.kilometers(true).barAt(1200.0)!!, .001)
        assertEquals((125.0 * 150 + 140.0 * 180) / 330, laps.kilometers(false).barAt(10.0)!!, .001)
        assertEquals(132.5, laps.heart.interpolate(687.5)!!, .001)
        assertEquals(330.0, laps.pace.interpolate(687.5)!!, .001)
    }

    @Test fun clockMapsDistanceToMovingTimeAndBack() {
        val data = parseProfile("""{"distance":[0,600,1000,1300],"time":[0,180,300,360]}""")!!
        assertEquals(Point(0.0, 0.0), data.clock.first())
        assertEquals(data.distance, data.clock.last().meters, .001)
        assertEquals(360.0, data.clock.last().value, .001)
        assertEquals(240.0, data.clock.interpolate(800.0)!!, .001)
        assertEquals(800.0, data.clock.map { Point(it.value, it.meters) }.interpolate(240.0)!!, .001)
        val laps = parseLaps("""[{"distance":500,"moving_time":150},{"distance":1250,"moving_time":450}]""")!!
        assertEquals(listOf(Point(0.0, 0.0), Point(500.0, 150.0), Point(1750.0, 600.0)), laps.clock)
    }

    @Test fun cursorResetsOnSwitchAndFollowsTouchesInTheNewView() {
        val cursor = ChartCursor()
        cursor.view = "HIGH/false/false/true"
        cursor.pick(.3)
        assertEquals(.3, cursor.marker!!, .0)
        // Switching the scale hides the cursor, and the same handler still moves it afterwards.
        cursor.view = "HIGH/false/false/false"
        assertNull(cursor.marker)
        cursor.pick(.6)
        assertEquals(.6, cursor.marker!!, .0)
        cursor.view = "HIGH/false/false/true"
        assertNull(cursor.marker)
        cursor.pick(.1)
        assertEquals(.1, cursor.marker!!, .0)
    }

    @Test fun missingGradeStopsTheRelativeHeightSeries() {
        val laps = parseLaps("""[
            {"distance":1000,"moving_time":200,"avg_grade":0},
            {"distance":1000,"moving_time":220,"avg_hr":128},
            {"distance":1000,"moving_time":240,"avg_grade":1}
        ]""")!!
        assertEquals(0.0, laps.heightAt(500.0)!!, .001)
        assertNull(laps.heightAt(1500.0))
        assertNull(laps.heightAt(3000.0))
        assertNull(laps.kilometers(false).barAt(400.0))
        assertEquals(128.0, laps.kilometers(false).barAt(1100.0)!!, .001)
        assertNull(parseProfile("""{"distance":[0,500],"time":[0,120]}""")!!.heightAt(120.0))
    }

    // The ±1 m dead band trims a metre at the start of each climb and each descent.
    @Test fun kilometreClimbCountsEveryRiseNotTheNetDifference() {
        val data = parseProfile("""{"distance":[0,500,1000,1500,2000],"time":[0,150,300,450,600],
            "altitude":[10,40,10,25,15]}""")!!
        val first = data.splits.first()
        assertEquals(0, first.elevation)
        assertEquals(29, first.climb)
        assertEquals(28, first.descent)
        assertEquals(13, data.splits.last().climb)
        assertEquals(8, data.splits.last().descent)
        assertEquals(data.gain, data.splits.sumOf { it.climb!! })
    }

    @Test fun altimeterJitterAddsNoClimb() {
        val data = parseProfile("""{"distance":[0,250,500,750,1000],"time":[0,60,120,180,240],
            "altitude":[100,101,99.5,101,100]}""")!!
        assertEquals(0, data.gain)
        assertEquals(0, data.splits.single().climb)
    }

    @Test fun effortCurvesFindBestWindowsOnMovingTime() {
        // 100 s at 4 m/s, a 60 s stop flagged as resting, then 100 s at 2 m/s.
        val time = (0..260).map { it.toDouble() }
        val distance = time.map { t -> if (t <= 100) 4 * t else if (t <= 160) 400.0 else 400 + 2 * (t - 160) }
        val heart = time.map { t -> if (t <= 100) 170.0 else if (t <= 160) null else 120.0 }
        val watts = time.map { t -> if (t <= 100) 300.0 else 150.0 }
        val curves = effortCurves(time, distance, heart, watts) { it in 101..160 }!!
        assertEquals(250.0, curves.pace.first { it.seconds == 10.0 }.value, .001)
        assertEquals(1000.0 / 3, curves.pace.last().value, 1.0)
        assertEquals(200.0, curves.pace.last().seconds, .001)
        assertEquals(170.0, curves.heartHigh.first().value, .001)
        assertEquals(120.0, curves.heartLow.first().value, .001)
        assertEquals(145.0, curves.heartHigh.last().value, 1.0)
        assertEquals(300.0, curves.power.first().value, .001)
        assertTrue(curves.pace.zipWithNext().all { (a, b) -> b.value >= a.value - .001 })
        assertEquals(262.5, curves.pace.effortAt(15.0)!!.value, 15.0)
        assertEquals(40.0, curves.pace.first { it.seconds == 10.0 }.meters, .001)
        assertEquals(600.0, curves.pace.last().meters, 1.0)
        // Along distance: 100 m at 4 m/s takes 25 s, the whole 600 m take 200 s of moving time.
        val lengths = curves.byDistance!!
        assertEquals(50.0, lengths.pace.first().meters, .001)
        assertEquals(250.0, lengths.pace.first().value, .001)
        assertEquals(250.0, lengths.pace.effortAt(100.0, byDistance = true)!!.value, .001)
        assertEquals(25.0, lengths.pace.effortAt(100.0, byDistance = true)!!.seconds, .5)
        assertEquals(600.0, lengths.pace.last().meters, .001)
        assertEquals(200.0, lengths.pace.last().seconds, 1.0)
        assertEquals(170.0, lengths.heartHigh.first().value, .001)
        assertEquals(120.0, lengths.heartLow.first().value, .001)
        assertEquals(145.0, lengths.heartHigh.last().value, 1.0)
        assertTrue(lengths.pace.zipWithNext().all { (a, b) -> b.meters > a.meters })
        assertNull(effortCurves(listOf(0.0, 5.0), listOf(0.0, 20.0), emptyList(), emptyList()) { false })
    }

    @Test fun denseCore80RejectsOutliersAndAveragesDenseCluster() {
        assertNull(denseCore80(doubleArrayOf()))
        assertEquals(155.0, denseCore80(doubleArrayOf(155.0))!!, .001)
        assertEquals(160.25, denseCore80(doubleArrayOf(120.0, 150.0, 160.0, 161.0, 170.0))!!, .001)
        assertEquals(152.5, denseCore80(doubleArrayOf(150.0, 152.0, 153.0, 155.0, 200.0))!!, .001)
        assertEquals(120.0, denseCore80(doubleArrayOf(100.0, 110.0, 120.0, 130.0, 140.0))!!, .001)
    }

    @Test fun mcpBackdropsClusterTiedWinningSegmentsAt80Percent() {
        // 30 s blocks separated by 30 s recovery (1 m/s, 100 W, 140 bpm) so no cross-boundary
        // window can match any block. Each group of five equal-primary blocks tests the 80% cluster:
        // Power (300 W): HR [125, 150, 160, 161, 170] -> 160.25; speed [2, 4, 4, 4, 4] -> 250 s/km
        // HeartHigh (180 bpm): watts [150, 260, 262, 264, 266] -> 263 W, 250 s/km
        // HeartLow (120 bpm): watts [140, 200, 202, 204, 206] -> 203 W, 333.333 s/km
        // Pace (5 m/s = 200 s/km): watts [180, 250, 252, 254, 256] -> 253 W; HR [130, 155, 156, 157, 158] -> 156.5
        data class Block(val speed: Double, val watts: Double, val hr: Double)
        val recovery = Block(1.0, 100.0, 140.0)
        val blocks = listOf(
            Block(2.0, 300.0, 125.0),
            Block(4.0, 300.0, 150.0),
            Block(4.0, 300.0, 160.0),
            Block(4.0, 300.0, 161.0),
            Block(4.0, 300.0, 170.0),

            Block(4.0, 150.0, 180.0),
            Block(4.0, 260.0, 180.0),
            Block(4.0, 262.0, 180.0),
            Block(4.0, 264.0, 180.0),
            Block(4.0, 266.0, 180.0),

            Block(3.0, 140.0, 120.0),
            Block(3.0, 200.0, 120.0),
            Block(3.0, 202.0, 120.0),
            Block(3.0, 204.0, 120.0),
            Block(3.0, 206.0, 120.0),

            Block(5.0, 180.0, 130.0),
            Block(5.0, 250.0, 155.0),
            Block(5.0, 252.0, 156.0),
            Block(5.0, 254.0, 157.0),
            Block(5.0, 256.0, 158.0)
        )
        val time = mutableListOf(0.0)
        val distance = mutableListOf(0.0)
        val heart = mutableListOf<Double?>(blocks.first().hr)
        val watts = mutableListOf<Double?>(blocks.first().watts)
        fun append(block: Block) {
            repeat(30) {
                time += time.last() + 1.0
                distance += distance.last() + block.speed
                heart += block.hr
                watts += block.watts
            }
        }
        blocks.forEachIndexed { index, block ->
            if (index > 0) append(recovery)
            append(block)
        }
        val curves = effortCurves(time, distance, heart, watts) { false }!!
        val byDistance = curves.byDistance!!

        val powerTime = curves.power.last { it.seconds <= 30.0 }
        assertEquals(300.0, powerTime.value, .001)
        assertEquals(250.0, powerTime.pace!!, .001)
        assertEquals(160.25, powerTime.heart!!, .001)

        // Under 10 s on time windows, pace backdrop is omitted to avoid short-window GPS noise.
        val fiveSecPower = curves.power.first { it.seconds == 5.0 }
        assertNull(fiveSecPower.pace)
        assertEquals(160.25, fiveSecPower.heart!!, .001)

        for (effort in listOf(
            curves.heartHigh.last { it.seconds <= 30.0 },
            byDistance.heartHigh.first { it.meters == 50.0 }
        )) {
            assertEquals(180.0, effort.value, .001)
            assertEquals(250.0, effort.pace!!, .001)
            assertEquals(263.0, effort.power!!, .001)
        }
        for (effort in listOf(
            curves.heartLow.last { it.seconds <= 30.0 },
            byDistance.heartLow.first { it.meters == 50.0 }
        )) {
            assertEquals(120.0, effort.value, .001)
            assertEquals(1000.0 / 3, effort.pace!!, .001)
            assertEquals(203.0, effort.power!!, .001)
        }
        for (effort in listOf(
            curves.pace.last { it.seconds <= 30.0 },
            byDistance.pace.first { it.meters == 50.0 }
        )) {
            assertEquals(200.0, effort.value, .001)
            assertEquals(253.0, effort.power!!, .001)
            assertEquals(156.5, effort.heart!!, .001)
        }
        assertEquals(listOf(Backdrop.PACE, Backdrop.HEART), mcpBackdrops(Channel.POWER, curves.power))
        assertEquals(listOf(Backdrop.POWER, Backdrop.PACE), mcpBackdrops(Channel.HEART, curves.heartHigh))
        assertEquals(listOf(Backdrop.POWER, Backdrop.HEART), mcpBackdrops(Channel.PACE, curves.pace))
        val withoutPower = effortCurves(time, distance, heart, emptyList()) { false }!!
        assertEquals(listOf(Backdrop.HEART), mcpBackdrops(Channel.PACE, withoutPower.pace))
        assertEquals(listOf(Backdrop.PACE), mcpBackdrops(Channel.HEART, withoutPower.heartHigh))
    }

    @Test fun logarithmicAndLinearInterpolationMatchCurveAxis() {
        val points = listOf(Point(10.0, 100.0), Point(100.0, 200.0))
        assertEquals(150.0, points.interpolate(55.0, logarithmic = false)!!, .001)
        assertEquals(150.0, points.interpolate(kotlin.math.sqrt(1000.0), logarithmic = true)!!, .001)
        val efforts = listOf(Effort(10.0, 100.0, 40.0), Effort(100.0, 200.0, 400.0))
        assertEquals(150.0, efforts.effortAt(55.0, logarithmic = false)!!.value, .001)
        assertEquals(150.0, efforts.effortAt(kotlin.math.sqrt(1000.0), logarithmic = true)!!.value, .001)
    }

    @Test fun powerPrefersMeasuredStreamAndMarksEstimate() {
        val measured = parseProfile("""{"distance":[0,100,200],"time":[0,20,40],"watts":[0,200,300],
            "watts_calc":[0,10,10]}""")!!
        assertFalse(measured.estimatedPower)
        assertEquals(300, measured.maxPower)
        assertEquals(250, measured.averagePower)
        assertEquals(250.0, measured.kilometers(false) { it.power }.barAt(100.0)!!, .001)
        val estimate = parseProfile("""{"distance":[0,100,200],"time":[0,20,40],"watts_calc":[0,100,null]}""")!!
        assertTrue(estimate.estimatedPower)
        assertEquals(100, estimate.averagePower)
        assertTrue(parseProfile("""{"distance":[0,100],"time":[0,20]}""")!!.power.isEmpty())
    }

    @Test fun deviceLapViewSitsBetweenKilometersAndLine() {
        val profile = sampleProfile()!!
        val laps = sampleLaps(profile)
        val views = profile.chartViews(Channel.HEART, laps)
        assertEquals(listOf(ChartView.KILOMETERS, ChartView.LAPS, ChartView.LINE), views.keys.toList())
        val bars = views.getValue(ChartView.LAPS)
        assertEquals(laps.size, bars.size)
        assertEquals(laps.map { it.pulse!!.toDouble() }, bars.map { it.value })
        // A shared boundary belongs to the next lap, the finish to the last one.
        assertEquals(laps[1].pulse!!.toDouble(), bars.barAt(laps[1].start)!!, .001)
        assertEquals(laps[0].pulse!!.toDouble(), bars.barAt(laps[1].start - .01)!!, .001)
        assertEquals(laps.last().pulse!!.toDouble(), bars.barAt(bars.last().end)!!, .001)
        assertNull(bars.barAt(-1.0))
        assertEquals(listOf(ChartView.KILOMETERS, ChartView.LINE), profile.chartViews(Channel.HEART, emptyList()).keys.toList())
        // Laps without pulse offer no lap view for the heart rate chart.
        val silent = laps.map { it.copy(pulse = null) }
        assertFalse(ChartView.LAPS in profile.chartViews(Channel.HEART, silent))
        assertTrue(ChartView.LAPS in profile.chartViews(Channel.PACE, silent))
    }

    @Test fun profileFromLapsUsesItsOwnSplitsAsDeviceLaps() {
        val laps = parseLaps("""[
            {"distance":500,"moving_time":150,"avg_hr":125},
            {"distance":1250,"moving_time":450,"avg_hr":140}
        ]""")!!
        val bars = laps.chartViews(Channel.PACE, emptyList()).getValue(ChartView.LAPS)
        assertEquals(listOf(ChartBar(0.0, 500.0, 300.0), ChartBar(500.0, 1750.0, 360.0)), bars)
        assertEquals(360.0, bars.barAt(laps.distance)!!, .001)
    }
}
