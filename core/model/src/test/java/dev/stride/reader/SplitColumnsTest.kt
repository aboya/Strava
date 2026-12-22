package dev.stride.reader

import org.junit.Assert.*
import org.junit.Test

class SplitColumnsTest {
    @Test fun calibrationPointsGiveTheFlatCost() {
        // 425 W on the flat, 391 W at 7.2 % and 389 W at 10.86 %, all at 180 bpm.
        val flat = HeartCost.hill(425.0, 180, 0.0)!!
        assertEquals(425.0 / 180, flat, 1e-9)
        assertEquals(flat, HeartCost.hill(391.0, 180, .072)!!, 1e-9)
        assertEquals(flat, HeartCost.hill(389.0, 180, .1086)!!, 1e-9)
        assertEquals(391.0 / 180, HeartCost.perBeat(391.0, 180)!!, 1e-9)
    }

    @Test fun correctionGrowsWithTheSlopeAndSkipsDescents() {
        val grades = listOf(0.0, .01, .03, .072, .09, .1086, .2, .45, .8)
        val factors = grades.map(HeartCost::factor)
        assertTrue(factors.zipWithNext().all { (a, b) -> b >= a })
        assertEquals(1.0, HeartCost.factor(-.08), 0.0)
        assertEquals(1.0, HeartCost.factor(Double.NaN), 0.0)
        // Past the last point the curve keeps the last slope and stays modest.
        assertTrue(HeartCost.factor(.45) in 1.1..1.2)
        assertEquals(HeartCost.factor(.45), HeartCost.factor(.8), 0.0)
        // Treadmill shape: the climbing share of the cost falls as the slope rises.
        assertEquals(9.81 / 19.5, HeartCost.climbEfficiency(0.0), 1e-9)
        assertTrue(HeartCost.climbEfficiency(.1) in 0.40..0.42 && HeartCost.climbEfficiency(.45) < .27)
    }

    @Test fun columnsRotateThroughAvailableValues() {
        val rows = listOf(
            Split(1000.0, 300.0, 20, 170, power = 300.0, climb = 25, descent = 5, temperature = 18.4, cadence = 88.0),
            Split(1000.0, 280.0, -10, 175, start = 1000.0, power = 310.0, climb = 2, descent = 12))
        assertEquals(SplitValue.defaults, SplitValue.columns(rows))
        assertEquals(SplitValue.entries.toList(), SplitValue.entries.filter { it.available(rows) })
        assertEquals(SplitValue.PER_BEAT, SplitValue.next(SplitValue.POWER, rows))
        assertEquals(SplitValue.TIME, SplitValue.next(SplitValue.CADENCE, rows))
        val first = rows.first()
        assertEquals(.02, first.grade!!, 1e-9)
        assertEquals("25/5", SplitValue.HEIGHT.text(first))
        assertEquals("1.76", SplitValue.PER_BEAT.text(first))
        assertEquals("18°", SplitValue.TEMPERATURE.text(first))
        assertEquals("176", SplitValue.CADENCE.text(first))
        assertEquals("—", SplitValue.CADENCE.text(rows[1]))
        // A descent is shown without correction.
        assertEquals(SplitValue.PER_BEAT.number(rows[1]), SplitValue.HILL.number(rows[1]))
    }

    @Test fun missingSensorsHideTheirColumnsAndValues() {
        val rows = listOf(Split(1000.0, 300.0, null, null))
        assertEquals(listOf(SplitValue.TIME, SplitValue.PACE), SplitValue.columns(rows))
        assertEquals(SplitValue.TIME, SplitValue.next(SplitValue.PACE, rows))
        assertNull(rows.first().grade)
        assertNull(SplitValue.HILL.number(Split(1000.0, 300.0, null, 170, power = 300.0)))
    }

    @Test fun streamsGiveTemperatureAndMovingCadence() {
        val bucket = SplitBucket()
        bucket.add(10.0, 150.0, 250.0, 1.0, temp = 20.0, rate = 90.0)
        bucket.add(10.0, 150.0, 250.0, 1.0, temp = 22.0, rate = 0.0)
        assertEquals(21.0, bucket.temperature!!, 1e-9)
        assertEquals(90.0, bucket.cadence!!, 1e-9)
    }
}
