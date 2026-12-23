package dev.stride.reader

import dev.stride.reader.workout.*
import org.junit.Assert.*
import org.junit.Test

class ChartPlotTest {
    private val run = parseProfile("""{"distance":[0,600,1000,1300],"time":[0,180,300,360],
        "altitude":[80,110,130,100],"heartrate":[120,125,135,140]}""")!!
    private val sample = sampleProfile()!!

    private fun plot(profile: Profile = run, channel: Channel = Channel.HEART, curve: Curve = Curve.OFF, byDistance: Boolean = false,
                     clocked: Boolean = false, logarithmic: Boolean = true, bars: List<ChartBar> = emptyList(),
                     behind: Backdrop? = Backdrop.ALTITUDE) =
        ChartPlot(profile, channel, curve, byDistance, clocked, logarithmic, bars, behind)

    @Test fun touchedPositionIsTheInverseOfTheDrawnOneInEveryView() {
        val plots = listOf(plot(), plot(clocked = true)) + listOf(true, false).flatMap { log ->
            listOf(true, false).map { plot(sample, curve = Curve.HIGH, byDistance = it, logarithmic = log, behind = null) }
        }
        for (plot in plots) for (share in listOf(0.0, .2, .5, .8, 1.0)) {
            assertEquals(share, plot.fraction(plot.position(share)!!), 1e-6)
        }
    }

    @Test fun clockedPlotSpreadsTheDistanceByMovingTime() {
        assertEquals(650.0, plot().position(.5)!!, .001)
        // Half of 360 seconds passes at 600 m.
        assertEquals(600.0, plot(clocked = true).position(.5)!!, .001)
        assertEquals(240.0, plot().timeAt(800.0), .001)
    }

    @Test fun marksStayInsideTheAxisAndGrow() {
        val plots = listOf(plot(), plot(clocked = true), plot(sample, curve = Curve.HIGH, logarithmic = false))
        for (plot in plots) {
            val marks = plot.linearMarks()
            assertTrue(marks.isNotEmpty())
            assertEquals(marks.map { it.at }.sorted(), marks.map { it.at })
            assertTrue(marks.all { it.at > 0 && it.at < .98 })
        }
        val windows = plot(sample, curve = Curve.HIGH).windowMarks()
        assertTrue(windows.isNotEmpty() && windows.all { it.at > 0 && it.at < 1.01 })
        assertEquals(listOf("500 м", "1 км"), plot().linearMarks().map { it.text })
    }

    @Test fun calloutNamesTheValueThePlaceAndTheBackdrop() {
        assertEquals("0.60 км", plot().callout(600.0)[1])
        assertEquals("3:00 · 0.60 км", plot(clocked = true).callout(600.0)[1])
        assertEquals("110 м", plot().callout(600.0)[2])
        assertEquals(2, plot(behind = null).callout(600.0).size)
        assertTrue(plot(bars = listOf(ChartBar(0.0, 1000.0, 128.0))).callout(600.0)[0].startsWith("128 "))
        // Past the last bar there is no value, and the label says so.
        assertTrue(plot(bars = listOf(ChartBar(0.0, 1000.0, 128.0))).callout(1200.0)[0].startsWith("— "))
    }

    @Test fun paceBackdropIsDrawnAsSpeedButReadAsPace() {
        val plot = plot(behind = Backdrop.PACE)
        val pace = plot.backdropAt(600.0)!!
        assertEquals(run.pace.interpolate(600.0)!!, pace, .001)
        assertEquals(1000 / pace, plot.shape(pace), 1e-9)
        assertEquals(.5, plot(behind = null).relief(7.0), .0)
    }
}
