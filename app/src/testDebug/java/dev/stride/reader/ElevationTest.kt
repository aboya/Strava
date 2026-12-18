package dev.stride.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ElevationTest {
    private val stub = Workout("1", "Run", "", "Run", "", emptyList(), 0, 0)

    private fun htmlWithElevation(reactBlock: String) = """
        <html><body>
        <div class="activity-summary"><h1 class="activity-name">Morning Run</h1></div>
        $reactBlock
        </body></html>
    """.trimIndent()

    @Test
    fun parsesDeviceElevationSource() {
        val html = htmlWithElevation(
            """<div data-react-class="CorrectElevation" data-react-props='{"activityId":1,"activeSource":"device","lookupExists":true}'></div>"""
        )
        val details = WorkoutHtml.details(html, stub)
        assertEquals("device", details.elevationSource)
        assertEquals("device", activityReport(details)["elevationSource"])
    }

    @Test
    fun parsesLookupElevationSource() {
        val html = htmlWithElevation(
            """<div data-react-class="CorrectElevation" data-react-props='{"activityId":1,"activeSource":"lookup","lookupExists":true}'></div>"""
        )
        val details = WorkoutHtml.details(html, stub)
        assertEquals("lookup", details.elevationSource)
        assertEquals("lookup", activityReport(details)["elevationSource"])
    }

    @Test
    fun returnsNullWhenCorrectElevationAbsent() {
        val details = WorkoutHtml.details(htmlWithElevation(""), stub)
        assertNull(details.elevationSource)
        assertNull(activityReport(details)["elevationSource"])
    }
}
