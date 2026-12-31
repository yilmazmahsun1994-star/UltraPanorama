package com.ultrapanorama.app.guide

import com.ultrapanorama.app.guide.CaptureGuide.Status
import com.ultrapanorama.app.stitch.PhotoList
import com.ultrapanorama.app.stitch.Shot
import com.ultrapanorama.app.stitch.Stitcher
import com.ultrapanorama.app.stitch.SyntheticScene
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.cos
import kotlin.math.sin

class CaptureGuideTest {
    /** Android's rotation matrix for a phone held as described; its columns are the device axes in world coordinates. */
    private fun matrix(yaw: Double, pitch: Double = 0.0, roll: Double = 0.0, quarterTurns: Int = 1): FloatArray {
        val a = Math.toRadians(yaw)
        val b = Math.toRadians(pitch)
        val c = Math.toRadians(roll)
        val forward = doubleArrayOf(sin(a) * cos(b), cos(a) * cos(b), sin(b))
        val levelRight = doubleArrayOf(cos(a), -sin(a), 0.0)
        val levelUp = doubleArrayOf(-sin(a) * sin(b), -cos(a) * sin(b), cos(b))
        val right = DoubleArray(3) { levelRight[it] * cos(c) - levelUp[it] * sin(c) }
        val up = DoubleArray(3) { levelUp[it] * cos(c) + levelRight[it] * sin(c) }
        // Seen from the front, the device's x axis points right, up, left or down as the phone is turned to the left.
        val (x, y) = when (quarterTurns) {
            0 -> right to up
            1 -> up to right.map { -it }.toDoubleArray()
            2 -> right.map { -it }.toDoubleArray() to up.map { -it }.toDoubleArray()
            else -> up.map { -it }.toDoubleArray() to right
        }
        return FloatArray(9) { i -> listOf(x[i / 3], y[i / 3], -forward[i / 3])[i % 3].toFloat() }
    }

    private var clock = 0.0
    private fun CaptureGuide.look(yaw: Double, pitch: Double = 0.0, roll: Double = 0.0) {
        clock += 0.02
        update(matrix(yaw, pitch, roll), 1, clock)
    }
    private fun CaptureGuide.shoot() = addFrame(pose!!)

    @Test
    fun readsAPhoneHeldSidewaysFacingNorth() {
        // Worked out by hand: the device's right edge points to the sky, its top to the west, its screen to the south.
        val guide = CaptureGuide()
        guide.update(floatArrayOf(0f, -1f, 0f, 0f, 0f, -1f, 1f, 0f, 0f), 1, 0.0)
        assertEquals(0.0, guide.pose!!.yaw, 1e-6)
        assertEquals(0.0, guide.pose!!.pitch, 1e-6)
        assertEquals(0.0, guide.pose!!.roll, 1e-6)
    }

    @Test
    fun readsTheSameDirectionInEveryDisplayRotation() {
        for (turns in 0..3) {
            val guide = CaptureGuide()
            guide.update(matrix(40.0, 12.0, 7.0, turns), turns, 0.0)
            assertEquals(40.0, guide.pose!!.yaw, 1e-3)
            assertEquals(12.0, guide.pose!!.pitch, 1e-3)
            assertEquals(7.0, guide.pose!!.roll, 1e-3)
        }
    }

    @Test
    fun showsTheTargetWhereItIsInThePicture() {
        val guide = CaptureGuide()
        guide.look(100.0, 5.0)
        assertTrue(guide.targetSpots().isEmpty())
        guide.shoot()
        // Turning right brings the right-hand target in from the right.
        guide.look(100.0 + guide.step - 10, 5.0)
        assertTrue(guide.targetSpots()[0]!!.x > 0.1)
        assertTrue(guide.hint, guide.hint.startsWith("Sağa dönün: 10"))
        guide.look(100.0 + guide.step, 5.0)
        assertEquals(0.0, guide.targetSpots()[0]!!.x, 1e-3)
        assertEquals(0.0, guide.targetSpots()[0]!!.y, 1e-3)
        assertEquals(Status.ALIGNED, guide.status)
        // Looking too high puts the target below the centre.
        guide.look(100.0 + guide.step, 11.0)
        assertTrue(guide.targetSpots()[0]!!.y > 0.05)
        assertEquals("Biraz aşağı indirin", guide.hint)
        // The same to the left.
        guide.look(100.0 - guide.step + 10, 5.0)
        assertTrue(guide.targetSpots()[0]!!.x < -0.1)
        assertTrue(guide.hint, guide.hint.startsWith("Sola dönün: 10"))
        assertNull(guide.targetSpots()[1]?.takeIf { it.x < 0.5 })
    }

    @Test
    fun describesProgressForTheStrip() {
        val guide = CaptureGuide()
        guide.look(170.0, 4.0)
        guide.shoot()
        guide.look(170.0 + guide.step, 10.0) // Crosses south, where compass angles jump from 180 to -180.
        assertEquals(6.0, guide.pitchError, 1e-3)
        assertTrue("the height to keep is below the centre", guide.heightSpot().y > 0.05)
        guide.shoot()
        assertEquals(guide.fieldOfView + guide.step, guide.sweep, 1e-3)
        assertEquals(170.0 + 2 * guide.step, guide.targetYaw!!, 1e-3)
        val range = guide.stripRange()
        assertTrue(170.0 - guide.fieldOfView / 2 in range)
        assertTrue(guide.targetYaw!! + guide.fieldOfView / 2 in range)
    }

    @Test
    fun warnsAboutGapsAndAskew() {
        val guide = CaptureGuide()
        guide.look(0.0)
        guide.shoot()
        guide.look(guide.step, 0.0, 9.0)
        assertEquals(Status.LEVEL, guide.status)
        guide.look(guide.fieldOfView * 0.8)
        assertEquals(Status.TOO_FAR, guide.status)
        assertTrue(guide.hint.endsWith("Sola geri gelin"))
        guide.look(0.0, -80.0)
        assertEquals(Status.TILTED, guide.status)
    }

    @Test
    fun aShakyHandDoesNotMakeTheTargetFlicker() {
        val guide = CaptureGuide()
        guide.look(0.0)
        guide.shoot()
        guide.look(guide.step - 2.5)
        assertEquals(Status.ALIGNED, guide.status)
        guide.look(guide.step - 4)
        assertEquals(Status.ALIGNED, guide.status)
        guide.look(guide.step + 1)
        assertTrue("the arrow must not flip right behind the target", guide.turnRight)
        guide.look(guide.step + 6)
        assertTrue(!guide.turnRight)
        guide.look(guide.step - 6)
        assertEquals(Status.TURN, guide.status)
        guide.look(guide.step - 4)
        assertEquals(Status.TURN, guide.status)
    }

    @Test
    fun isReadyOnlyAfterAStillMomentOnTheTarget() {
        val guide = CaptureGuide()
        repeat(100) { guide.look(0.0) }
        assertTrue("the first frame is up to the user", !guide.readyToShoot)
        guide.shoot()
        // Sweeping across the target at 30 degrees per second must not trigger.
        var yaw = 0.0
        while (yaw < guide.step + 6) {
            yaw += 0.6
            guide.look(yaw)
            assertEquals(0.0, guide.holdProgress, 0.0)
        }
        // Holding still beside the target must not trigger either.
        repeat(100) { guide.look(guide.step + 8) }
        assertTrue(!guide.readyToShoot)
        // On the target, a hand that trembles a little is still enough.
        var readings = 0
        while (!guide.readyToShoot) {
            assertTrue("never ready", readings++ < 60)
            guide.look(guide.step + 0.1 * sin(clock * 25))
        }
        assertTrue("ready after ${readings * 0.02} s", readings * 0.02 in 0.4..0.8)
        guide.shoot()
        assertTrue("one photo per target", !guide.readyToShoot)
    }

    /** Follows the guide around the full circle, across north, and stitches the photos it asked for. */
    @Test
    fun followingTheGuideGivesACompletePanorama() {
        nu.pattern.OpenCV.loadLocally()
        for (direction in listOf(1, -1)) {
            val random = Random(5)
            val guide = CaptureGuide()
            val shots = mutableListOf<Shot>()
            var yaw = 150.0
            guide.look(yaw)
            while (guide.status != Status.COMPLETE) {
                assertTrue("the guide never finishes", shots.size < 20)
                guide.shoot()
                guide.pose!!.let { shots += Shot(it.yaw, it.pitch, it.roll) }
                var moves = 0
                while (guide.status != Status.ALIGNED && guide.status != Status.COMPLETE) {
                    assertTrue("the target is never reached", moves++ < 100)
                    yaw += direction
                    guide.look(yaw, random.nextDouble() * 3 - 1.5, random.nextDouble() * 3 - 1.5)
                }
            }
            assertEquals(360.0, guide.sweep, 1e-6)
            assertTrue("${shots.size} frames", shots.size in 11..13)
            if (direction < 0) continue // Stitching once is enough.
            val scene = SyntheticScene(0.72 * 1200, 11)
            val photos = shots.mapIndexed { i, shot -> scene.photograph(shot, 1200, 900, 0.72, i + 1) }
            val result = Stitcher(PhotoList(photos), 0.72, Long.MAX_VALUE).stitch()
            assertEquals(emptyList<Int>(), result.skipped)
            assertEquals(360.0, result.fieldOfViewDegrees, 2.0)
        }
    }
}
