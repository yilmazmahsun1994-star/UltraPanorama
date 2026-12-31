package com.ultrapanorama.app.stitch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.BeforeClass
import org.junit.Test
import org.opencv.core.Core
import org.opencv.core.Mat

/** Stitches photos taken from a synthetic scene and compares the result with the scene itself. */
class StitcherTest {
    private val focalRatio = 0.72 // Close to a phone's main camera (about 26 mm equivalent).
    private val width = 1600
    private val height = 1200

    private fun photos(scene: SyntheticScene, shots: List<Shot>) =
        shots.mapIndexed { i, shot -> scene.photograph(shot, width, height, focalRatio, i + 1) }

    private fun assertMatchesScene(name: String, scene: SyntheticScene, image: Mat, maxError: Double, minPsnr: Double) {
        val result = scene.compare(image)
        println("$name: ${image.cols()}x${image.rows()}, ${result.matches} points, error median %.2f p95 %.2f px, PSNR %.1f dB".format(result.medianError, result.p95Error, result.psnr))
        assertTrue("too few points found: ${result.matches}", result.matches > 200)
        assertTrue("95% of points should be within $maxError px, was ${result.p95Error}", result.p95Error < maxError)
        assertTrue("PSNR should be over $minPsnr dB, was ${result.psnr}", result.psnr > minPsnr)
    }

    @Test
    fun joinsAHandheldSweep() {
        val scene = SyntheticScene(focalRatio * width, 1)
        val shots = listOf(Shot(-50.0, 1.0, 0.8), Shot(-26.0, -1.5, -1.0), Shot(0.0, 0.5, 0.5), Shot(24.0, 1.5, 1.2), Shot(51.0, -1.0, -0.7))
        // The lens data is deliberately 6 percent off.
        val result = Stitcher(PhotoList(photos(scene, shots)), focalRatio * 1.06, Long.MAX_VALUE).stitch()
        assertEquals(emptyList<Int>(), result.skipped)
        assertEquals(168.0, result.fieldOfViewDegrees, 6.0)
        assertMatchesScene("sweep", scene, result.image, 3.0, 30.0)
    }

    @Test
    fun evensOutExposureAndWorksRightToLeftWithoutLensData() {
        val scene = SyntheticScene(focalRatio * width, 2)
        val shots = listOf(Shot(30.0, gain = 1.12), Shot(5.0, 1.0, gain = 0.9), Shot(-20.0, -1.0, gain = 1.05))
        val result = Stitcher(PhotoList(photos(scene, shots)), null, Long.MAX_VALUE).stitch()
        assertEquals(emptyList<Int>(), result.skipped)
        assertMatchesScene("exposure", scene, result.image, 3.0, 27.0)
    }

    @Test
    fun joinsAFullCircle() {
        val scene = SyntheticScene(focalRatio * width, 3)
        val shots = List(13) { Shot(it * 360.0 / 13 - 170, if (it % 2 == 0) 1.0 else -1.0, if (it % 3 == 0) 1.0 else -0.5) }
        val result = Stitcher(PhotoList(photos(scene, shots)), focalRatio, Long.MAX_VALUE).stitch()
        assertEquals(emptyList<Int>(), result.skipped)
        assertEquals(360.0, result.fieldOfViewDegrees, 2.0)
        assertMatchesScene("circle", scene, result.image, 3.0, 28.0)
    }

    @Test
    fun keepsTheHorizonLevelWhenTheCameraIsTilted() {
        val scene = SyntheticScene(focalRatio * width, 8)
        val shots = listOf(Shot(-48.0, 10.0, 0.8), Shot(-24.0, 12.0, -0.8), Shot(1.0, 10.5, 0.4), Shot(25.0, 12.0, 0.6), Shot(50.0, 11.0, -0.8))
        val result = Stitcher(PhotoList(photos(scene, shots)), focalRatio, Long.MAX_VALUE).stitch()
        // A tilted horizon would bend the result by dozens of pixels.
        assertMatchesScene("tilted", scene, result.image, 8.0, 27.0)
    }

    @Test
    fun joinsUprightPhotos() {
        val scene = SyntheticScene(focalRatio * width, 10)
        val shots = listOf(Shot(-39.0, 2.0, 0.8), Shot(-13.0, 3.5, -0.9), Shot(13.0, 2.5, 0.4), Shot(40.0, 3.0, 0.9))
        // Width and height change places; the hint still refers to the longer side.
        val photos = shots.mapIndexed { i, shot -> scene.photograph(shot, height, width, focalRatio * width / height, i + 1) }
        val result = Stitcher(PhotoList(photos), focalRatio, Long.MAX_VALUE).stitch()
        assertEquals(emptyList<Int>(), result.skipped)
        assertTrue("upright photos give a taller panorama, was ${result.image.rows()}", result.image.rows() > 1250)
        // The photos fit each other to a fraction of a pixel; their tilt leaves the horizon a fifth of a degree off.
        assertMatchesScene("upright", scene, result.image, 8.0, 27.0)
    }

    /** The app tells people that a third of the previous photo is enough. */
    @Test
    fun joinsFramesThatShareOnlyAThird() {
        val scene = SyntheticScene(focalRatio * width, 9)
        val shots = listOf(Shot(-44.0, 1.0, 0.8), Shot(1.0, -1.0, -0.6), Shot(45.0, 0.5, 0.5))
        val result = Stitcher(PhotoList(photos(scene, shots)), focalRatio * 0.95, Long.MAX_VALUE).stitch()
        assertEquals(emptyList<Int>(), result.skipped)
        assertMatchesScene("third", scene, result.image, 4.0, 27.0)
    }

    @Test
    fun leavesOutAFrameFromElsewhere() {
        val scene = SyntheticScene(focalRatio * width, 4)
        val other = SyntheticScene(focalRatio * width, 5)
        val frames = photos(scene, listOf(Shot(-12.0), Shot(12.0))) + photos(other, listOf(Shot(30.0)))
        assertEquals(listOf(2), Stitcher(PhotoList(frames), focalRatio, Long.MAX_VALUE).stitch().skipped)
    }

    @Test
    fun refusesFramesWithoutOverlap() {
        val scene = SyntheticScene(focalRatio * width, 6)
        try {
            Stitcher(PhotoList(photos(scene, listOf(Shot(-60.0), Shot(60.0)))), focalRatio, Long.MAX_VALUE).stitch()
            fail("Frames that share nothing must not be joined")
        } catch (e: StitchException) {
            assertTrue(e.message!!.contains("ortak alan"))
        }
    }

    @Test
    fun respectsTheSizeLimit() {
        val scene = SyntheticScene(focalRatio * width, 7)
        val result = Stitcher(PhotoList(photos(scene, listOf(Shot(-14.0), Shot(14.0)))), focalRatio, 500_000).stitch()
        assertTrue(result.image.total() in 450_000..500_000)
        assertTrue(Core.mean(result.image).`val`[0] > 50)
    }

    companion object {
        @BeforeClass @JvmStatic
        fun loadOpenCv() = nu.pattern.OpenCV.loadLocally()
    }
}
