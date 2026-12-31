package com.ultrapanorama.app.stitch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.BeforeClass
import org.junit.Test
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.imgproc.Imgproc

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
        val seam = meanColumnDifference(result.image, 0, result.image.cols() - 1)
        val neighbour = (
            meanColumnDifference(result.image, 0, 1) +
                meanColumnDifference(result.image, result.image.cols() - 2, result.image.cols() - 1)
            ) / 2
        assertTrue("the 360° edges should meet without a visible jump ($seam vs $neighbour)", seam < neighbour * 4 + 8)
    }

    private fun meanColumnDifference(image: Mat, left: Int, right: Int): Double {
        val a = image.col(left)
        val b = image.col(right)
        return try {
            Core.norm(a, b, Core.NORM_L1) / (image.rows() * 3.0)
        } finally {
            a.release(); b.release()
        }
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
    fun correctsCalibratedLensDistortionBeforeStitching() {
        val scene = SyntheticScene(focalRatio * width, 11)
        val shots = listOf(Shot(-44.0), Shot(-22.0), Shot(0.0), Shot(22.0), Shot(44.0))
        val coefficient = 0.12
        val distorted = photos(scene, shots).map { distort(it, coefficient) }
        val calibration = LensCalibration(
            width, height, 0, focalRatio * width, focalRatio * width,
            (width - 1) / 2.0, (height - 1) / 2.0, 0.0,
            doubleArrayOf(coefficient, 0.0, 0.0, 0.0, 0.0)
        )
        val result = Stitcher(PhotoList(distorted), focalRatio, Long.MAX_VALUE, lensCalibration = calibration).stitch()
        assertEquals(emptyList<Int>(), result.skipped)
        assertMatchesScene("lens correction", scene, result.image, 4.0, 27.0)
    }

    private fun distort(image: Mat, coefficient: Double): Mat {
        val width = image.cols()
        val height = image.rows()
        val focal = focalRatio * width
        val cx = (width - 1) / 2.0
        val cy = (height - 1) / 2.0
        val mapX = Mat(height, width, CvType.CV_32F)
        val mapY = Mat(height, width, CvType.CV_32F)
        val rowX = FloatArray(width)
        val rowY = FloatArray(width)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val xd = (x - cx) / focal
                val yd = (y - cy) / focal
                var xu = xd
                var yu = yd
                repeat(5) {
                    val radial = 1 + coefficient * (xu * xu + yu * yu)
                    xu = xd / radial
                    yu = yd / radial
                }
                rowX[x] = (cx + xu * focal).toFloat()
                rowY[x] = (cy + yu * focal).toFloat()
            }
            mapX.put(y, 0, rowX)
            mapY.put(y, 0, rowY)
        }
        val result = Mat()
        Imgproc.remap(image, result, mapX, mapY, Imgproc.INTER_CUBIC, Core.BORDER_REFLECT_101)
        mapX.release(); mapY.release(); image.release()
        return result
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
