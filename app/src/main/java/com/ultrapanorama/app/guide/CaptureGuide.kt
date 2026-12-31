package com.ultrapanorama.app.guide

import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Where the rear camera points, in degrees. [yaw] grows when turning right and is not wrapped, so a full turn adds 360.
 * [pitch] is positive when looking up, [roll] when the phone leans clockwise.
 *
 * [right], [up] and [forward] are the axes of the upright picture in world coordinates (z points to the sky).
 */
class Pose(
    val yaw: Double, val pitch: Double, val roll: Double,
    internal val right: DoubleArray, internal val up: DoubleArray, internal val forward: DoubleArray
)

/** A place in the picture, measured from its centre in picture widths; [y] points down. */
class Spot(val x: Double, val y: Double)

/**
 * Leads the user from frame to frame. The first frame may point anywhere; after it, the next frame is due one [step]
 * beyond either end of the sweep, at the height of the first frame.
 */
class CaptureGuide {
    enum class Status { START, TILTED, TURN, LEVEL, ALIGNED, TOO_FAR, COMPLETE }

    /** Focal length divided by the picture's width. */
    var focalRatio = DEFAULT_FOCAL_RATIO

    var pose: Pose? = null
        private set
    var status = Status.START
        private set

    /** What the user should do now, or empty if there is nothing to say. */
    var hint = ""
        private set

    /** Whether frames are taken by themselves; only changes the wording. */
    var autoCapture = false

    /** Whether this panorama has frames from before the sensor was last off, which the guide knows nothing about. */
    var hasEarlierFrames = false

    /** How much of the required moment of stillness on the target has passed, from 0 to 1. */
    var holdProgress = 0.0
        private set

    /** The camera has been on the target and still for long enough to take a sharp photo. */
    val readyToShoot get() = holdProgress >= 1

    private class Sample(val time: Double, val pose: Pose)

    private val samples = ArrayDeque<Sample>()
    private var steadySince: Double? = null
    private val yaws = mutableListOf<Double>()
    private var firstPitch = 0.0

    val fieldOfView get() = Math.toDegrees(2 * atan(0.5 / focalRatio))

    /** Turn between frames: half the picture, adjusted so that a full circle takes a whole number of frames. */
    val step get() = 360 / ceil(360 / (fieldOfView * STEP_IN_PICTURES))

    val hasFrames get() = yaws.isNotEmpty()

    /** Width of the scene covered so far, in degrees. */
    val sweep get() = if (yaws.isEmpty()) 0.0 else min(360.0, yaws.max() - yaws.min() + fieldOfView)

    /**
     * Takes a new sensor reading. [r] is Android's rotation matrix (row-major, from device to world axes) and
     * [quarterTurns] is the display rotation, Surface.ROTATION_0 to ROTATION_270. [time] is in seconds.
     */
    fun update(r: FloatArray, quarterTurns: Int, time: Double) {
        fun column(c: Int, sign: Int) = DoubleArray(3) { sign * r[3 * it + c].toDouble() }
        val right: DoubleArray
        val up: DoubleArray
        when (quarterTurns) {
            1 -> { right = column(1, -1); up = column(0, 1) }
            2 -> { right = column(0, -1); up = column(1, -1) }
            3 -> { right = column(1, 1); up = column(0, -1) }
            else -> { right = column(0, 1); up = column(1, 1) }
        }
        val forward = column(2, -1) // The rear camera looks away from the screen.
        val heading = Math.toDegrees(atan2(forward[0], forward[1]))
        val previous = pose?.yaw ?: heading
        val now = Pose(
            previous + wrap(heading - previous),
            Math.toDegrees(asin(forward[2].coerceIn(-1.0, 1.0))),
            Math.toDegrees(atan2(-right[2], up[2])),
            right, up, forward
        )
        pose = now
        evaluate()
        val still = turnRate(now, time) < MAX_TURN_RATE
        val since = if (still && status == Status.ALIGNED) steadySince ?: time else null
        steadySince = since
        holdProgress = if (since == null) 0.0 else ((time - since) / HOLD_TIME).coerceIn(0.0, 1.0)
    }

    /** How fast the phone turns, in degrees per second, measured over a short window to even out sensor noise. */
    private fun turnRate(now: Pose, time: Double): Double {
        samples += Sample(time, now)
        while (samples.size > 2 && samples[1].time <= time - RATE_WINDOW) samples.removeFirst()
        val old = samples.first()
        if (time - old.time < RATE_WINDOW / 2) return Double.MAX_VALUE
        // For small turns the distance between unit vectors is the angle in radians.
        val turn = max(distance(old.pose.forward, now.forward), distance(old.pose.right, now.right))
        return Math.toDegrees(turn) / (time - old.time)
    }

    private fun distance(a: DoubleArray, b: DoubleArray) = sqrt((0 until 3).sumOf { (a[it] - b[it]) * (a[it] - b[it]) })

    fun addFrame(at: Pose) {
        if (yaws.isEmpty()) firstPitch = at.pitch
        yaws += at.yaw
        restartHold()
        evaluate()
    }

    /** Forgets the frames but keeps following the phone. */
    fun clearFrames() {
        yaws.clear()
        restartHold()
        evaluate()
    }

    private fun restartHold() {
        steadySince = null
        holdProgress = 0.0
    }

    /** Forgets everything. Needed after the sensor was off, because its zero direction may have changed. */
    fun reset() {
        pose = null
        samples.clear()
        clearFrames()
    }

    /** Directions of the next frame, nearest first: one beyond each end of the sweep, or none when the circle is closed. */
    private fun targets(): List<Double> {
        if (yaws.isEmpty()) return emptyList()
        val gap = 360 - (yaws.max() - yaws.min())
        if (gap <= CLOSED_GAP * step) return emptyList()
        val advance = min(step, gap / 2)
        val current = pose?.yaw ?: yaws.last()
        return listOf(yaws.max() + advance, yaws.min() - advance).sortedBy { abs(it - current) }
    }

    /** Where the next frames' centres appear in the picture, nearest first. Null means behind the camera. */
    fun targetSpots(): List<Spot?> {
        val p = pose ?: return emptyList()
        return targets().map { spot(p, it, firstPitch) }
    }

    /** Direction of the nearest target, or null if none is left. */
    val targetYaw get() = targets().firstOrNull()

    /** Whether to turn right for the next frame. A target only just passed does not count as lying behind. */
    val turnRight: Boolean get() {
        val current = pose?.yaw ?: return true
        val target = targetYaw ?: return true
        return if (abs(target - current) > LEAVE_TOLERANCE) target > current else target > yaws.average()
    }

    /** Where the height to keep, straight ahead, appears in the picture. Before the first frame any height is right. */
    fun heightSpot(): Spot {
        val p = pose ?: return Spot(0.0, 0.0)
        return if (yaws.isEmpty()) Spot(0.0, 0.0) else spot(p, p.yaw, firstPitch) ?: Spot(0.0, 0.0)
    }

    /** How many degrees the camera points above (positive) or below the first frame. */
    val pitchError get() = pose?.let { if (yaws.isEmpty()) 0.0 else it.pitch - firstPitch } ?: 0.0

    /** The part of the circle to show in the progress strip: all frames, room for the next ones, and the camera. */
    fun stripRange(): ClosedFloatingPointRange<Double> {
        val current = pose?.yaw ?: 0.0
        val margin = fieldOfView / 2 + step
        val low = min((yaws.minOrNull() ?: current) - margin, current - 5)
        val high = max((yaws.maxOrNull() ?: current) + margin, current + 5)
        val spare = max(0.0, MIN_STRIP - (high - low)) / 2
        return low - spare..high + spare
    }

    private fun spot(p: Pose, yaw: Double, pitch: Double): Spot? {
        val a = Math.toRadians(yaw)
        val b = Math.toRadians(pitch)
        val direction = doubleArrayOf(sin(a) * cos(b), cos(a) * cos(b), sin(b))
        val depth = dot(direction, p.forward)
        if (depth < 0.1) return null
        return Spot(focalRatio * dot(direction, p.right) / depth, -focalRatio * dot(direction, p.up) / depth)
    }

    private fun evaluate() {
        val p = pose
        if (p == null) {
            set(Status.START, "")
            return
        }
        if (abs(p.pitch) > MAX_PITCH) {
            set(Status.TILTED, "Telefonu dik tutun")
            return
        }
        if (yaws.isEmpty()) {
            set(Status.START, if (hasEarlierFrames) "Son kareyle örtüşecek şekilde çekin" else "İlk kareyi çekin")
            return
        }
        val target = targets().firstOrNull()
        if (target == null) {
            set(Status.COMPLETE, "Tur tamamlandı, birleştirebilirsiniz")
            return
        }
        val turn = target - p.yaw
        val tilt = firstPitch - p.pitch
        // Once reached, a target is only lost by a clear move away, so that a shaky hand does not make it flicker.
        val reached = status == Status.ALIGNED || status == Status.LEVEL
        val tolerance = if (reached) LEAVE_TOLERANCE else REACH_TOLERANCE
        val side = if (turn > 0) "Sağa" else "Sola"
        when {
            yaws.minOf { abs(it - p.yaw) } > MAX_TURN_IN_PICTURES * fieldOfView ->
                set(Status.TOO_FAR, "Fazla döndünüz • $side geri gelin")
            yaws.size == 1 && abs(yaws[0] - p.yaw) < 5 -> set(Status.TURN, "Sağa ya da sola dönün")
            abs(turn) > tolerance -> set(Status.TURN, "$side dönün: ${abs(turn).roundToInt()}°")
            abs(tilt) > tolerance -> set(Status.TURN, if (tilt > 0) "Biraz yukarı kaldırın" else "Biraz aşağı indirin")
            abs(p.roll) > MAX_ROLL -> set(Status.LEVEL, "Telefonu ufka paralel tutun")
            else -> set(Status.ALIGNED, if (autoCapture) "Sabit tutun" else "Şimdi çekin")
        }
    }

    private fun set(newStatus: Status, newHint: String) {
        status = newStatus
        hint = newHint
    }

    private fun wrap(angle: Double) = angle - 360 * floor((angle + 180) / 360)

    private fun dot(a: DoubleArray, b: DoubleArray) = a[0] * b[0] + a[1] * b[1] + a[2] * b[2]

    companion object {
        /** Typical for a phone's main camera; used when the camera does not report its lens data. */
        const val DEFAULT_FOCAL_RATIO = 0.72
        const val MAX_ROLL = 5.0

        private const val STEP_IN_PICTURES = 0.5
        private const val MAX_TURN_IN_PICTURES = 2.0 / 3 // The stitcher needs about a third of a picture in common.
        private const val CLOSED_GAP = 1.25
        private const val REACH_TOLERANCE = 3.0
        private const val LEAVE_TOLERANCE = 4.5
        private const val MAX_PITCH = 60.0
        private const val MIN_STRIP = 200.0
        private const val RATE_WINDOW = 0.15
        private const val MAX_TURN_RATE = 4.0 // Blurs a 1/60 s exposure by about 3 pixels at 12 megapixels.
        private const val HOLD_TIME = 0.4
    }
}
