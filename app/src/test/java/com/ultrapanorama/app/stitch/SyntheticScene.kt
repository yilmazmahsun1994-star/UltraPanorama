package com.ultrapanorama.app.stitch

import org.opencv.calib3d.Calib3d
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfDMatch
import org.opencv.core.MatOfKeyPoint
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Point
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.features2d.BFMatcher
import org.opencv.features2d.SIFT
import org.opencv.imgproc.Imgproc
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.log10

/** Camera direction in degrees, and the brightness of the photo. */
class Shot(val yaw: Double, val pitch: Double = 0.0, val roll: Double = 0.0, val gain: Double = 1.0)

/** A made-up 360 degree world printed on a cylinder, from which photos with known directions can be taken. */
class SyntheticScene(private val scale: Double, seed: Long, texture: Mat? = null) {
    private val width = (2 * PI * scale).toInt()
    private val height = (1.9 * scale).toInt()
    val world: Mat = texture ?: paint(seed)

    private fun paint(seed: Long): Mat {
        val random = Random(seed)
        Core.setRNGSeed(seed.toInt())
        val sum = Mat(height, width, CvType.CV_32FC3, Scalar(125.0, 125.0, 125.0))
        for (octave in 2..7) {
            val cells = 1 shl octave
            val noise = Mat(cells, cells * 3, CvType.CV_32FC3)
            Core.randn(noise, 0.0, 26.0 / (1 + 0.35 * octave))
            Imgproc.resize(noise, noise, sum.size(), 0.0, 0.0, Imgproc.INTER_CUBIC)
            Core.add(sum, noise, sum)
            noise.release()
        }
        val image = Mat()
        sum.convertTo(image, CvType.CV_8U)
        sum.release()
        repeat(2500) {
            val centre = Point(random.nextDouble() * width, random.nextDouble() * height)
            val size = scale * (0.004 + 0.03 * random.nextDouble() * random.nextDouble())
            val colour = Scalar(20.0 + random.nextInt(190), 20.0 + random.nextInt(190), 20.0 + random.nextInt(190))
            if (random.nextBoolean()) {
                Imgproc.ellipse(image, centre, Size(size, size * (0.4 + random.nextDouble())), random.nextInt(180).toDouble(), 0.0, 360.0, colour, -1, Imgproc.LINE_AA)
            } else {
                Imgproc.rectangle(image, centre, Point(centre.x + size, centre.y + size * 2 * random.nextDouble()), colour, -1)
            }
        }
        return image
    }

    /** Takes a photo; [focalRatio] is the focal length divided by the photo's width. */
    fun photograph(shot: Shot, width: Int, height: Int, focalRatio: Double, noiseSeed: Int): Mat {
        val rotation = mul(
            mul(rotationOf(0.0, Math.toRadians(shot.yaw), 0.0), rotationOf(Math.toRadians(shot.pitch), 0.0, 0.0)),
            rotationOf(0.0, 0.0, Math.toRadians(shot.roll))
        )
        val f = focalRatio * width
        val mapX = Mat(height, width, CvType.CV_32F)
        val mapY = Mat(height, width, CvType.CV_32F)
        val rowX = FloatArray(width)
        val rowY = FloatArray(width)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val cx = (x + 0.5 - width / 2.0) / f
                val cy = (y + 0.5 - height / 2.0) / f
                val wx = rotation[0] * cx + rotation[1] * cy + rotation[2]
                val wy = rotation[3] * cx + rotation[4] * cy + rotation[5]
                val wz = rotation[6] * cx + rotation[7] * cy + rotation[8]
                rowX[x] = ((atan2(wx, wz) + PI) / (2 * PI) * this.width - 0.5).toFloat()
                rowY[x] = (wy / hypot(wx, wz) * scale + this.height / 2.0 - 0.5).toFloat()
            }
            mapX.put(y, 0, rowX)
            mapY.put(y, 0, rowY)
        }
        val photo = Mat()
        Imgproc.remap(world, photo, mapX, mapY, Imgproc.INTER_CUBIC, Core.BORDER_WRAP)
        mapX.release(); mapY.release()
        photo.convertTo(photo, CvType.CV_32F, shot.gain)
        val noise = Mat(photo.size(), photo.type())
        Core.setRNGSeed(noiseSeed)
        Core.randn(noise, 0.0, 2.0)
        Core.add(photo, noise, photo)
        photo.convertTo(photo, CvType.CV_8U)
        noise.release()
        return photo
    }

    /** How well a panorama agrees with the real scene after moving, turning and scaling it as a whole. */
    class Agreement(val matches: Int, val medianError: Double, val p95Error: Double, val psnr: Double)

    fun compare(panorama: Mat): Agreement {
        // Repeat the world so that a panorama may cross its left and right edges.
        val twice = Mat()
        Core.hconcat(listOf(world, world), twice)
        val sift = SIFT.create(6000)
        fun features(image: Mat): Pair<Array<Point>, Mat> {
            val points = MatOfKeyPoint()
            val descriptors = Mat()
            sift.detectAndCompute(image, Mat(), points, descriptors)
            return points.toArray().map { it.pt }.toTypedArray() to descriptors
        }
        val (points, descriptors) = features(panorama)
        val (worldPoints, worldDescriptors) = features(world)
        val knn = mutableListOf<MatOfDMatch>()
        BFMatcher.create().knnMatch(descriptors, worldDescriptors, knn, 2)
        val good = knn.map { it.toArray() }.filter { it.size == 2 && it[0].distance < 0.7f * it[1].distance }.map { it[0] }
        val from = good.map { points[it.queryIdx] }
        // Unwrap the world position with the nearest full turn, judged from the typical offset.
        val period = world.cols().toDouble()
        val offsets = good.map { worldPoints[it.trainIdx].x - points[it.queryIdx].x }
        val wrapped = offsets.map { ((it % period) + period) % period }
        val typical = wrapped.sorted()[wrapped.size / 2]
        val to = good.mapIndexed { i, m ->
            val p = worldPoints[m.trainIdx]
            Point(p.x + (typical - offsets[i]).let { Math.round(it / period) * period }, p.y)
        }
        val inliers = Mat()
        val transform = Calib3d.estimateAffinePartial2D(MatOfPoint2f(*from.toTypedArray()), MatOfPoint2f(*to.toTypedArray()), inliers, Calib3d.RANSAC, 12.0)
        val t = DoubleArray(6).also { transform.get(0, 0, it) }
        val errors = from.indices.filter { inliers.get(it, 0)[0] > 0 }.map {
            hypot(t[0] * from[it].x + t[1] * from[it].y + t[2] - to[it].x, t[3] * from[it].x + t[4] * from[it].y + t[5] - to[it].y)
        }.sorted()

        val expected = Mat()
        Imgproc.warpAffine(twice, expected, transform, panorama.size(), Imgproc.INTER_AREA or Imgproc.WARP_INVERSE_MAP, Core.BORDER_WRAP)
        val difference = Mat()
        // A light blur leaves out sensor noise and sub-pixel sharpness, but not misplaced or doubled objects.
        val a = Mat(); val b = Mat()
        Imgproc.GaussianBlur(panorama, a, Size(5.0, 5.0), 0.0)
        Imgproc.GaussianBlur(expected, b, Size(5.0, 5.0), 0.0)
        // Overall brightness is a free choice of the stitcher.
        val ma = Core.mean(a); val mb = Core.mean(b)
        Core.multiply(b, Scalar(ma.`val`[0] / mb.`val`[0], ma.`val`[1] / mb.`val`[1], ma.`val`[2] / mb.`val`[2]), b)
        Core.absdiff(a, b, difference)
        difference.convertTo(difference, CvType.CV_32F)
        val mse = Core.norm(difference).let { it * it } / (difference.total() * 3)
        return Agreement(errors.size, errors[errors.size / 2], errors[errors.size * 95 / 100], 10 * log10(255.0 * 255.0 / mse))
    }
}

/** Serves ready-made photos, as the app's loader does with files. */
class PhotoList(private val photos: List<Mat>) : FrameSource {
    override val count get() = photos.size
    override fun longSide(index: Int) = maxOf(photos[index].cols(), photos[index].rows())
    override fun load(index: Int, minLongSide: Int): Mat = photos[index].clone()
}
