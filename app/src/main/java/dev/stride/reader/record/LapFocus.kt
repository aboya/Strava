package dev.stride.reader.record

import dev.stride.reader.MapInsets

/** Room for the thick line of a lap at the edges, and for the round buttons on the right. In dp. */
private const val EDGE = 16.0
private const val BUTTONS = 50.0
private const val TAB = 40.0

/** Free parts of the track map: beside the open panel of laps and above it, or everything but the tab of a closed one. */
internal fun lapAreas(open: Boolean, panelWidth: Double, panelHeight: Double, cardHeight: Double): List<MapInsets> {
    val top = cardHeight + EDGE
    val right = BUTTONS + EDGE
    return if (open) listOf(MapInsets(panelWidth + EDGE, top, right, EDGE), MapInsets(EDGE, top, right, panelHeight + EDGE))
    else listOf(MapInsets(TAB + EDGE, top, right, EDGE))
}
