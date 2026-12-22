package dev.stride.reader

import dev.stride.reader.workout.SplitSelection
import dev.stride.reader.workout.splitRowAt
import org.junit.Assert.assertEquals
import org.junit.Test

class SplitSelectionTest {
    @Test fun tappingAgainClearsJustThatRow() {
        val selection = SplitSelection()
        selection.finish(1)
        selection.finish(4)
        assertEquals(setOf(1, 4), selection.marked)
        selection.finish(1)
        assertEquals(setOf(4), selection.marked)
    }

    @Test fun draggingOnlyAddsTheFinalRowAndPreservesEarlierSelections() {
        val selection = SplitSelection()
        selection.finish(2)
        selection.pointAt(0)
        selection.pointAt(1)
        assertEquals(1, selection.preview)
        assertEquals(setOf(2), selection.marked)
        selection.finish(0, 3)
        assertEquals(setOf(2, 3), selection.marked)
        assertEquals(-1, selection.preview)
        selection.finish(1, 2)
        assertEquals(setOf(2, 3), selection.marked)
    }

    @Test fun cancellingForScrollDiscardsOnlyThePreview() {
        val selection = SplitSelection()
        selection.finish(1)
        selection.pointAt(2)
        selection.cancel()
        assertEquals(-1, selection.preview)
        assertEquals(setOf(1), selection.marked)
    }

    @Test fun pointerTracksRowsAndStopsAtTheTableEdges() {
        assertEquals(0, splitRowAt(-12f, 250, 5))
        assertEquals(0, splitRowAt(49.9f, 250, 5))
        assertEquals(1, splitRowAt(50f, 250, 5))
        assertEquals(3, splitRowAt(162f, 250, 5))
        assertEquals(4, splitRowAt(275f, 250, 5))
    }
}
