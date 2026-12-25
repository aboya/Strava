package dev.stride.reader.record

import dev.stride.reader.localized
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * A running track of two straights and two bends, [length] m around by its name. [innerRadius] is that of the inner
 * edge of lane 1. A bend is a half circle, or in a double bend track an arc of [bigRadius] between two of
 * [innerRadius] that turn by [turn] degrees each. A lane is measured [firstLine] m from the inner edge in lane 1 and
 * 0.20 m from the line in the others.
 *
 * Where the dimensions are from: docs/stadium.md. The names are saved, new ones may be added anywhere.
 */
enum class StadiumType(val length: Int, val straight: Double, val innerRadius: Double, override val lanes: Int,
                       val bigRadius: Double = innerRadius, val turn: Double = 90.0,
                       private val firstLine: Double = 0.30, val laneWidth: Double = 1.22) : Loop {
    M400(400, 84.39, 36.50, 9),
    M400R36(400, 85.96, 36.0, 8),
    M400S80(400, 80.0, 37.898, 8),
    M400D51(400, 79.997, 34.0, 8, bigRadius = 51.543, turn = 70.0),
    M400D48(400, 98.527, 24.0, 8, bigRadius = 48.0, turn = 60.0),
    M400D40(400, 97.265, 27.082, 8, bigRadius = 40.022, turn = 53.0),
    M333(333, 80.90, 27.0, 6),
    M333R36(333, 52.62, 36.0, 6),
    M300(300, 75.24, 23.5, 6),
    M300R34(300, 40.04, 34.8, 8, firstLine = 0.20),
    M250(250, 67.50, 18.0, 6),
    M200(200, 42.823, 18.0, 6, firstLine = 0.20),
    M200S60(200, 60.0, 12.532, 6, firstLine = 0.20),
    M200R17(200, 45.0, 17.308, 6, firstLine = 0.20),
    M200R20(200, 36.54, 20.0, 6, firstLine = 0.20),
    M200R21(200, 32.0, 21.446, 6, firstLine = 0.20);

    val label get() = localized(R.string.recording_stadium, length.toString())
    val doubleBend get() = bigRadius != innerRadius

    /** From the inner edge of the track to the line that lane [lane] is measured on. */
    override fun outset(lane: Int) = (lane - 1) * laneWidth + if (lane == 1) firstLine else 0.20

    override val turnsAlike get() = 2
    override fun line(outset: Double): LoopLine = LaneShape(this, outset)
}

/** Where the laps of a run on a stadium end. Null [meters]: with every lap of the stadium. */
enum class AutoLap(val meters: Double?) { LAP(null), KM(1000.0), M1600(1600.0) }

data class StadiumLane(val type: StadiumType = StadiumType.M400, val lane: Int = 1) {
    val outset get() = type.outset(lane)
    val lapMeters get() = LaneShape(this).lap

    companion object {
        /** Null for a stadium or a lane that this version does not have. */
        fun of(type: String?, lane: Int): StadiumLane? =
            StadiumType.entries.find { it.name == type }?.takeIf { lane in 1..it.lanes }?.let { StadiumLane(it, lane) }
    }
}

/** What the sport button of the record screen offers. A stadium is a run whose track is laid on the lane. */
enum class RecordMode(val sport: WorkoutSport) {
    BIKE(WorkoutSport.BIKE), RUN(WorkoutSport.RUN), WALK(WorkoutSport.WALK), STADIUM(WorkoutSport.RUN);

    val label get() = if (this == STADIUM) localized(R.string.recording_mode_stadium) else sport.label
}

/**
 * The measured line of a lane in its own plane: the centre in the middle, u along the straights. [along] runs
 * counter-clockwise from the start of the lower straight.
 */
class LaneShape(straight: Double, innerRadius: Double, bigRadius: Double, turnDegrees: Double, outset: Double) : LoopLine {
    constructor(type: StadiumType, outset: Double) : this(type.straight, type.innerRadius, type.bigRadius, type.turn, outset)

    constructor(lane: StadiumLane) : this(lane.type, lane.outset)

    private val half = straight / 2
    private val small = innerRadius + outset
    private val big = bigRadius + outset
    // What the small arcs of a bend turn, and what one half of the big one does.
    private val turn = turnDegrees * PI / 180
    private val rest = PI / 2 - turn
    // The centres of the small arcs are up and down from the end of the straight, that of the big one is back from it.
    private val up = (big - small) * cos(turn)
    private val back = (big - small) * sin(turn)
    private val top = small + up
    private val bend = 2 * small * turn + 2 * big * rest
    override val lap = 2 * straight + 2 * bend

    override fun locate(u: Double, v: Double): LoopLine.Spot {
        if (abs(u) <= half) return if (v < 0) LoopLine.Spot(u + half, -v - top, 0.0, -1.0)
            else LoopLine.Spot(2 * half + bend + half - u, v - top, 0.0, 1.0)
        // The left bend is the right one turned around.
        val side = if (u > 0) 1.0 else -1.0
        val x = side * u - half
        val y = side * v
        val start = if (u > 0) 2 * half else 4 * half + bend
        fun arc(cx: Double, cy: Double, radius: Double, from: Double, angle: Double): LoopLine.Spot {
            val r = hypot(x - cx, y - cy).coerceAtLeast(1e-9)
            return LoopLine.Spot(start + from + radius * (atan2(y - cy, x - cx) - angle), r - radius, side * (x - cx) / r, side * (y - cy) / r)
        }
        return when {
            abs(atan2(y, x + back)) < rest -> arc(-back, 0.0, big, small * turn, -rest)
            y < 0 -> arc(0.0, -up, small, 0.0, -PI / 2)
            else -> arc(0.0, up, small, small * turn + 2 * big * rest, rest)
        }
    }

    override fun place(along: Double, offset: Double): Pair<Double, Double> {
        val s = along.mod(lap)
        fun turned(way: Double, side: Double): Pair<Double, Double> {
            val first = small * turn
            val second = first + 2 * big * rest
            fun at(cx: Double, cy: Double, radius: Double, angle: Double) =
                side * (half + cx + (radius + offset) * cos(angle)) to side * (cy + (radius + offset) * sin(angle))
            return when {
                way < first -> at(0.0, -up, small, way / small - PI / 2)
                way < second -> at(-back, 0.0, big, (way - first) / big - rest)
                else -> at(0.0, up, small, (way - second) / small + rest)
            }
        }
        return when {
            s < 2 * half -> s - half to -top - offset
            s < 2 * half + bend -> turned(s - 2 * half, 1.0)
            s < 4 * half + bend -> half - (s - 2 * half - bend) to top + offset
            else -> turned(s - 4 * half - bend, -1.0)
        }
    }
}
