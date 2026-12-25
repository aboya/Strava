package dev.stride.reader.record

/**
 * A closed way that is run around in one of several lanes. All that [StadiumTrack] knows about a stadium: what its
 * bends are like is up to the implementation, [StadiumType] in the app and any other curve in the tests.
 */
interface Loop {
    val lanes: Int

    /** How many times the loop looks the same while it is turned around once. */
    val turnsAlike: Int

    /** How far out lane [lane], from 1, is. Only the differences count. */
    fun outset(lane: Int): Double

    /** The line [outset] m out, also between the lanes. */
    fun line(outset: Double): LoopLine
}

/** One line of a [Loop] in a plane of its own, with the centre of the loop near its zero. */
interface LoopLine {
    val lap: Double

    /** The nearest place of the line, [offset] m outside of it (inside below 0), and the outward normal there. */
    class Spot(val along: Double, val offset: Double, val nu: Double, val nv: Double)

    fun locate(u: Double, v: Double): Spot

    /** Counter-clockwise. [along] may be any number of laps. */
    fun place(along: Double, offset: Double = 0.0): Pair<Double, Double>

    /** The shorter way between two places, in −lap/2..lap/2. */
    fun step(from: Double, to: Double): Double = (to - from).mod(lap).let { if (it > lap / 2) it - lap else it }
}
