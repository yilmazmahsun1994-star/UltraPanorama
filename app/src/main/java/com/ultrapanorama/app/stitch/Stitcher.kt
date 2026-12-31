package com.ultrapanorama.app.stitch

import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.DMatch
import org.opencv.core.Mat
import org.opencv.core.MatOfDMatch
import org.opencv.core.MatOfKeyPoint
import org.opencv.core.Rect
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.calib3d.Calib3d
import org.opencv.features2d.BFMatcher
import org.opencv.features2d.SIFT
import org.opencv.imgproc.Imgproc
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** The photos to join. Frames are loaded one by one, so they never all have to fit in memory. */
interface FrameSource {
    val count: Int

    /** Length in pixels of the frame's longer side at full resolution. */
    fun longSide(index: Int): Int

    /** Clockwise rotation applied to make the decoded photo upright, if known. */
    fun orientationDegrees(index: Int): Int? = null

    /** Loads a frame as 8-bit BGR with its longer side at least [minLongSide], or at full size if it is smaller. */
    fun load(index: Int, minLongSide: Int): Mat
}

/** A failure the user can act on; [message] is shown as is. */
class StitchException(message: String) : Exception(message)

/** [image] is 8-bit BGR and owned by the caller. [skipped] lists the frames (from 0) that could not be placed. */
class StitchResult(val image: Mat, val skipped: List<Int>, val fieldOfViewDegrees: Double)

/** Camera2 lens calibration for a photo before its requested JPEG orientation is applied. */
class LensCalibration(
    val width: Int,
    val height: Int,
    val orientationDegrees: Int,
    val fx: Double,
    val fy: Double,
    val cx: Double,
    val cy: Double,
    val skew: Double,
    val coefficients: DoubleArray
) {
    init {
        require(width > 0 && height > 0)
        require(orientationDegrees in setOf(0, 90, 180, 270))
        require(fx > 0 && fy > 0 && coefficients.size in setOf(4, 5, 8, 12, 14))
        require(listOf(fx, fy, cx, cy, skew).all { it.isFinite() } && coefficients.all { it.isFinite() })
    }

    internal fun correct(image: Mat, photoOrientationDegrees: Int = orientationDegrees): Mat {
        require(photoOrientationDegrees in setOf(0, 90, 180, 270))
        val raw = when (photoOrientationDegrees) {
            90 -> Mat().also { Core.rotate(image, it, Core.ROTATE_90_COUNTERCLOCKWISE) }
            180 -> Mat().also { Core.rotate(image, it, Core.ROTATE_180) }
            270 -> Mat().also { Core.rotate(image, it, Core.ROTATE_90_CLOCKWISE) }
            else -> image
        }
        val scaleX = raw.cols().toDouble() / width
        val scaleY = raw.rows().toDouble() / height
        val correctedRaw = Mat()
        val camera = Mat.eye(3, 3, CvType.CV_64F)
        val distortion = Mat(1, coefficients.size, CvType.CV_64F)
        val identity = Mat.eye(3, 3, CvType.CV_64F)
        val mapX = Mat()
        val mapY = Mat()
        try {
            camera.put(
                0, 0,
                fx * scaleX, skew * scaleX, cx * scaleX,
                0.0, fy * scaleY, cy * scaleY,
                0.0, 0.0, 1.0
            )
            distortion.put(0, 0, *coefficients)
            val size = Size(raw.cols().toDouble(), raw.rows().toDouble())
            val outputCamera = Calib3d.getOptimalNewCameraMatrix(camera, distortion, size, 0.0, size)
            try {
                Calib3d.initUndistortRectifyMap(camera, distortion, identity, outputCamera, size, CvType.CV_32FC1, mapX, mapY)
                Imgproc.remap(raw, correctedRaw, mapX, mapY, Imgproc.INTER_CUBIC, Core.BORDER_REFLECT_101)
            } finally {
                outputCamera.release()
            }
        } catch (e: Throwable) {
            correctedRaw.release()
            throw e
        } finally {
            camera.release(); distortion.release(); identity.release(); mapX.release(); mapY.release()
            if (raw !== image) raw.release()
        }
        return when (photoOrientationDegrees) {
            90 -> Mat().also { Core.rotate(correctedRaw, it, Core.ROTATE_90_CLOCKWISE); correctedRaw.release() }
            180 -> Mat().also { Core.rotate(correctedRaw, it, Core.ROTATE_180); correctedRaw.release() }
            270 -> Mat().also { Core.rotate(correctedRaw, it, Core.ROTATE_90_COUNTERCLOCKWISE); correctedRaw.release() }
            else -> correctedRaw
        }
    }
}

/**
 * Joins photos taken by turning on the spot into one cylindrical panorama.
 *
 * Alignment, exposure and seams are worked out on small copies. The full-resolution result is then rendered in vertical
 * strips, holding only the frames that touch the current strip.
 *
 * @param focalRatioHint focal length divided by the longer side of the photo, from the lens data, if known.
 * @param maxOutputPixels the panorama is scaled down if it would be larger than this.
 * @param lensCalibration camera calibration used to correct lens distortion, if the camera provides it.
 */
class Stitcher(
    private val source: FrameSource,
    private val focalRatioHint: Double?,
    private val maxOutputPixels: Long,
    private val progress: (percent: Int, stage: String) -> Unit = { _, _ -> },
    private val lensCalibration: LensCalibration? = null
) {
    /** A placed frame. [yaw] is not wrapped, so a sweep past 180 degrees keeps increasing. */
    private class Frame(val index: Int, val rotation: DoubleArray, val yaw: Double, val pitch: Double, val aspect: Double)

    /** A piece of the cylinder: pixel (x, y) looks at angle [left] + (x + 0.5) / scale and height [top] + (y + 0.5) / scale. */
    private class View(val left: Double, val top: Double, val scale: Double, val width: Int, val height: Int)

    private class Features(val points: Array<DoubleArray>, val descriptors: Mat, val width: Int, val height: Int)

    private class Layout(val view: View, val labels: Mat, val crop: Rect, val gains: List<Scalar>)

    fun stitch(): StitchResult {
        if (source.count < 2) throw StitchException("Birleştirmek için en az 2 kare gerekli.")
        val features = List(source.count) { i ->
            progress(25 * i / source.count, "Ayrıntılar aranıyor: kare ${i + 1}/${source.count}")
            detect(i)
        }
        progress(25, "Kareler eşleştiriliyor")
        val pairs: List<PairMatches>
        val startFocal: Double
        try {
            val matched = matchAll(features)
            startFocal = chooseFocal(matched)
            pairs = matched.onEach { pair ->
                RotationSolver.ransac(pair.points, startFocal, seedOf(pair))?.let { pair.relative = it.rotation; pair.inliers = it.inliers }
            }.filter { it.isReliable }
        } finally {
            features.forEach { it.descriptors.release() }
        }

        progress(40, "Kareler hizalanıyor")
        val (frames, focal) = align(features, pairs, startFocal)
        val placed = frames.map { it.index }.toSet()
        val skipped = features.indices.filter { it !in placed }
        val distinct = dropDuplicates(frames, focal)
        if (distinct.size < 2) throw StitchException("Kareler neredeyse aynı yeri gösteriyor. Telefonu çevirerek çekin.")

        progress(50, "Pozlama ve dikiş yerleri hesaplanıyor")
        val layout = planSeams(distinct, focal)
        try {
            val image = render(distinct, focal, layout)
            return StitchResult(image, skipped, Math.toDegrees(layout.crop.width / layout.view.scale))
        } finally {
            layout.labels.release()
        }
    }

    // ---- Alignment ----

    private fun loadScaled(index: Int, longSide: Int): Mat {
        var image = source.load(index, longSide)
        lensCalibration?.let {
            val corrected = try {
                it.correct(image, source.orientationDegrees(index) ?: it.orientationDegrees)
            } catch (e: Throwable) {
                image.release()
                throw e
            }
            image.release()
            image = corrected
        }
        val current = max(image.cols(), image.rows())
        if (current <= longSide * 1.05) return image
        val factor = longSide.toDouble() / current
        val small = Mat()
        Imgproc.resize(image, small, Size((image.cols() * factor).roundToInt().toDouble(), (image.rows() * factor).roundToInt().toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
        image.release()
        return small
    }

    private fun detect(index: Int): Features {
        val image = loadScaled(index, WORK_SIZE)
        val gray = Mat()
        Imgproc.cvtColor(image, gray, Imgproc.COLOR_BGR2GRAY)
        val keypoints = MatOfKeyPoint()
        val descriptors = Mat()
        SIFT.create(MAX_FEATURES, 3, 0.02).detectAndCompute(gray, Mat(), keypoints, descriptors)
        // Points are stored at WORK_SIZE scale even if the photo itself is smaller.
        val scale = WORK_SIZE.toDouble() / max(gray.cols(), gray.rows())
        val points = keypoints.toArray().map {
            doubleArrayOf((it.pt.x + 0.5 - gray.cols() / 2.0) * scale, (it.pt.y + 0.5 - gray.rows() / 2.0) * scale)
        }.toTypedArray()
        val result = Features(points, descriptors, gray.cols(), gray.rows())
        image.release(); gray.release(); keypoints.release()
        return result
    }

    private fun matchAll(features: List<Features>): List<PairMatches> {
        val result = mutableListOf<PairMatches>()
        val total = features.size * (features.size - 1) / 2
        var done = 0
        for (a in features.indices) for (b in a + 1 until features.size) {
            progress(25 + 15 * done++ / total, "Kareler eşleştiriliyor: ${a + 1} ile ${b + 1}")
            val points = match(features[a], features[b])
            if (points.size >= PairMatches.MIN_INLIERS) result += PairMatches(a, b, points)
        }
        return result
    }

    private fun match(a: Features, b: Features): Array<DoubleArray> {
        if (a.descriptors.rows() < 2 || b.descriptors.rows() < 2) return emptyArray()
        val matcher = BFMatcher.create(Core.NORM_L2, false)
        val knn = mutableListOf<MatOfDMatch>()
        matcher.knnMatch(a.descriptors, b.descriptors, knn, 2)
        val bestForB = HashMap<Int, DMatch>()
        for (candidates in knn) {
            val m = candidates.toArray()
            candidates.release()
            if (m.size < 2 || m[0].distance > 0.75f * m[1].distance) continue
            val previous = bestForB[m[0].trainIdx]
            if (previous == null || m[0].distance < previous.distance) bestForB[m[0].trainIdx] = m[0]
        }
        return bestForB.values.sortedBy { it.queryIdx }
            .map { a.points[it.queryIdx] + b.points[it.trainIdx] }.toTypedArray()
    }

    private fun seedOf(pair: PairMatches) = 1000L * pair.a + pair.b

    /** Tries a range of focal lengths on the best pairs and keeps the one that explains the matches best. */
    private fun chooseFocal(pairs: List<PairMatches>): Double {
        val strongest = pairs.sortedByDescending { it.points.size }.take(4)
        val ratios = focalRatioHint?.let { hint -> listOf(0.75, 0.87, 1.0, 1.15, 1.33).map { it * hint } }
            ?: listOf(0.5, 0.6, 0.72, 0.86, 1.04, 1.25, 1.5, 1.8, 2.2)
        return WORK_SIZE * ratios.minBy { ratio ->
            strongest.sumOf { RotationSolver.ransac(it.points, ratio * WORK_SIZE, seedOf(it))?.cost ?: 0.0 }
        }
    }

    private fun align(features: List<Features>, pairs: List<PairMatches>, startFocal: Double): Pair<List<Frame>, Double> {
        // Link frames through their strongest overlaps first, which gives a maximum spanning tree per group.
        val group = IntArray(features.size) { it }
        fun root(i: Int): Int = if (group[i] == i) i else root(group[i]).also { group[i] = it }
        val links = pairs.sortedByDescending { it.inliers.size }.filter { pair ->
            val a = root(pair.a)
            val b = root(pair.b)
            if (a != b) group[a] = b
            a != b
        }
        val members = features.indices.groupBy { root(it) }.values.maxBy { it.size }
        if (members.size < 2) {
            throw StitchException("Kareler arasında ortak alan bulunamadı. Her karede öncekinin en az üçte biri görünmeli.")
        }

        // Walk the tree from its first frame; every step is (from, to).
        val steps = mutableListOf<Pair<Int, Int>>()
        val rotationOf = hashMapOf(members[0] to identity())
        val queue = ArrayDeque(listOf(members[0]))
        while (queue.isNotEmpty()) {
            val from = queue.removeFirst()
            for (link in links) {
                val to = if (link.a == from) link.b else if (link.b == from) link.a else continue
                if (to in rotationOf) continue
                val relative = if (link.a == from) link.relative else transpose(link.relative)
                rotationOf[to] = mul(rotationOf.getValue(from), relative)
                steps += from to to
                queue += to
            }
        }

        val local = members.withIndex().associate { (position, index) -> index to position }
        val rotations = Array(members.size) { rotationOf.getValue(members[it]) }
        // Repeated patterns such as windows or tiles can produce convincing but wrong matches. Those contradict the
        // stronger links, so leave them out.
        val usable = pairs.filter { it.a in local && it.b in local }.filter { pair ->
            val expected = mul(transpose(rotationOf.getValue(pair.a)), rotationOf.getValue(pair.b))
            angleBetween(expected, pair.relative) < MAX_DISAGREEMENT
        }.map { pair ->
            PairMatches(local.getValue(pair.a), local.getValue(pair.b), pair.points).also { it.inliers = pair.inliers }
        }
        val focal = RotationSolver.bundleAdjust(rotations, usable, startFocal, focalRatioHint?.times(WORK_SIZE))
        RotationSolver.straighten(rotations)

        val wrapped = rotations.map { atan2(it[2], it[8]) }
        val yaw = DoubleArray(members.size)
        yaw[0] = wrapped[0]
        for ((from, to) in steps) {
            val f = local.getValue(from)
            val t = local.getValue(to)
            yaw[t] = yaw[f] + wrap(wrapped[t] - wrapped[f])
        }
        val frames = members.mapIndexed { i, index ->
            val r = rotations[i]
            Frame(index, r, yaw[i], atan2(r[5], hypot(r[2], r[8])), features[index].height.toDouble() / features[index].width)
        }.sortedBy { it.yaw }
        return frames to focal / WORK_SIZE
    }

    private fun wrap(angle: Double) = angle - 2 * PI * floor((angle + PI) / (2 * PI))

    /** Frames of nearly the same view add nothing but extra seams. */
    private fun dropDuplicates(frames: List<Frame>, focal: Double): List<Frame> {
        val kept = mutableListOf<Frame>()
        for (frame in frames) {
            val fov = 2 * atan(min(1.0, 1 / frame.aspect) / 2 / focal)
            if (kept.none { abs(it.yaw - frame.yaw) < 0.08 * fov && abs(it.pitch - frame.pitch) < 0.08 * fov }) kept += frame
        }
        return kept
    }

    // ---- Projection ----

    /**
     * Renders [image] as seen through [view], starting [offset] pixels from the view's left edge.
     * Pixels outside the photo are filled with its mirrored border, and [valid] (if given) marks the real ones.
     */
    private fun warp(image: Mat, frame: Frame, focal: Double, view: View, offset: Int, width: Int, valid: Mat?): Mat {
        val r = frame.rotation
        val w = image.cols()
        val h = image.rows()
        val f = focal * max(w, h)
        val sin = DoubleArray(width)
        val cos = DoubleArray(width)
        val inFront = BooleanArray(width)
        for (x in 0 until width) {
            val angle = view.left + (offset + x + 0.5) / view.scale
            sin[x] = kotlin.math.sin(angle)
            cos[x] = kotlin.math.cos(angle)
            // On a sweep of a full circle or more, a frame may only appear at its own turn.
            inFront[x] = abs(wrap(angle - frame.yaw)) < PI / 2
        }
        val mapX = Mat(view.height, width, CvType.CV_32F)
        val mapY = Mat(view.height, width, CvType.CV_32F)
        val rowX = FloatArray(width)
        val rowY = FloatArray(width)
        val rowValid = ByteArray(width)
        valid?.create(view.height, width, CvType.CV_8U)
        for (y in 0 until view.height) {
            val v = view.top + (y + 0.5) / view.scale
            for (x in 0 until width) {
                val z = r[2] * sin[x] + r[5] * v + r[8] * cos[x]
                var px = -w.toDouble()
                var py = -h.toDouble()
                var inside = false
                if (inFront[x] && z > 0.05) {
                    px = f * (r[0] * sin[x] + r[3] * v + r[6] * cos[x]) / z + w / 2.0 - 0.5
                    py = f * (r[1] * sin[x] + r[4] * v + r[7] * cos[x]) / z + h / 2.0 - 0.5
                    inside = px >= 0 && py >= 0 && px <= w - 1 && py <= h - 1
                }
                rowX[x] = px.coerceIn(-0.9 * w, 1.9 * w).toFloat()
                rowY[x] = py.coerceIn(-0.9 * h, 1.9 * h).toFloat()
                rowValid[x] = if (inside) -1 else 0
            }
            mapX.put(y, 0, rowX)
            mapY.put(y, 0, rowY)
            valid?.put(y, 0, rowValid)
        }
        val result = Mat()
        Imgproc.remap(image, result, mapX, mapY, Imgproc.INTER_CUBIC, Core.BORDER_REFLECT_101)
        mapX.release(); mapY.release()
        return result
    }

    /** The part of the cylinder the frames cover, at most one full turn. */
    private fun coverage(frames: List<Frame>, focal: Double, scale: Double): View {
        val circular = coversFullCircle(frames, focal)
        var left = Double.MAX_VALUE
        var right = -Double.MAX_VALUE
        var top = Double.MAX_VALUE
        var bottom = -Double.MAX_VALUE
        for (frame in frames) {
            val halfW = 0.5 * min(1.0, 1 / frame.aspect) / focal
            val halfH = 0.5 * min(1.0, frame.aspect) / focal
            for (i in 0..40) for (side in 0 until 4) {
                val t = i / 20.0 - 1
                val x = halfW * (if (side == 0) -1.0 else if (side == 1) 1.0 else t)
                val y = halfH * (if (side == 2) -1.0 else if (side == 3) 1.0 else t)
                val r = frame.rotation
                val wx = r[0] * x + r[1] * y + r[2]
                val wy = r[3] * x + r[4] * y + r[5]
                val wz = r[6] * x + r[7] * y + r[8]
                val angle = frame.yaw + wrap(atan2(wx, wz) - frame.yaw)
                val height = (wy / max(1e-6, hypot(wx, wz))).coerceIn(-MAX_SLOPE, MAX_SLOPE)
                left = min(left, angle); right = max(right, angle)
                top = min(top, height); bottom = max(bottom, height)
            }
        }
        if (circular) {
            left = frames.first().yaw
            right = left + 2 * PI
        } else if (right - left > 2 * PI) {
            val middle = (left + right) / 2
            left = middle - PI
            right = middle + PI
        }
        return View(left, top, scale, floor((right - left) * scale).toInt(), floor((bottom - top) * scale).toInt())
    }

    /** A circular render is safe only when every angular gap is covered by its neighbouring photos. */
    private fun coversFullCircle(frames: List<Frame>, focal: Double): Boolean {
        if (frames.size < 3) return false
        val intervals = frames.map { frame ->
            val center = (frame.yaw % (2 * PI) + 2 * PI) % (2 * PI)
            val halfWidth = 0.5 * min(1.0, 1 / frame.aspect) / focal
            center to halfWidth
        }.sortedBy { it.first }
        return intervals.indices.all { i ->
            val here = intervals[i]
            val next = intervals[(i + 1) % intervals.size]
            val gap = if (i + 1 < intervals.size) next.first - here.first else next.first + 2 * PI - here.first
            gap <= here.second + next.second
        }
    }

    // ---- Exposure and seams ----

    /** [labels] holds, for each pixel of [view], 1 + the position of the frame to show there, or 0. */

    private fun planSeams(frames: List<Frame>, focal: Double): Layout {
        val view = coverage(frames, focal, focal * SEAM_SIZE)
        val images = mutableListOf<Mat>()
        val masks = mutableListOf<Mat>()
        try {
            val erode = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(3.0, 3.0))
            for (frame in frames) {
                val small = loadScaled(frame.index, SEAM_SIZE)
                val mask = Mat()
                images += warp(small, frame, focal, view, 0, view.width, mask)
                // Stay clear of the photo's edge, so that the smoothed masks never reach outside it at full size.
                Imgproc.erode(mask, mask, erode, org.opencv.core.Point(-1.0, -1.0), 2, Core.BORDER_CONSTANT, Scalar(0.0))
                masks += mask
                small.release()
            }
            val gains = balanceExposure(images, masks)
            val circular = coversFullCircle(frames, focal)
            val circularFrame = if (circular) 0 else null
            val edgeBand = if (circular) ceil(
                0.5 * min(1.0, 1 / frames[0].aspect) / focal * view.scale
            ).toInt().coerceAtLeast(1) else 0
            val labels = findSeams(images, masks, gains, view.width, view.height, circularFrame, edgeBand)
            val crop = if (circular) largestFullWidthRectangle(labels, view.width, view.height)
                ?: largestFilledRectangle(labels, view.width, view.height)
            else largestFilledRectangle(labels, view.width, view.height)
            if (crop.width < 32 || crop.height < 32) {
                throw StitchException("Kareler dikey olarak çok kaymış. Telefonu aynı yükseklikte tutarak çevirin.")
            }
            val mat = Mat(view.height, view.width, CvType.CV_8U)
            mat.put(0, 0, labels)
            return Layout(view, mat, crop, gains)
        } finally {
            images.forEach { it.release() }
            masks.forEach { it.release() }
        }
    }

    /** One gain per frame and colour channel that makes overlapping areas agree without drifting from the originals. */
    private fun balanceExposure(images: List<Mat>, masks: List<Mat>): List<Scalar> {
        val n = images.size
        val systems = Array(3) { Array(n) { DoubleArray(n) } }
        val right = Array(3) { DoubleArray(n) }
        val common = Mat()
        val usable = Mat()
        val low = Scalar(6.0, 6.0, 6.0)
        val high = Scalar(248.0, 248.0, 248.0)
        for (i in 0 until n) for (j in i + 1 until n) {
            Core.bitwise_and(masks[i], masks[j], common)
            if (Core.countNonZero(common) < 100) continue
            // Clipped shadows and highlights say nothing about the exposure difference.
            for (image in listOf(images[i], images[j])) {
                Core.inRange(image, low, high, usable)
                Core.bitwise_and(common, usable, common)
            }
            val count = Core.countNonZero(common).toDouble()
            if (count < 100) continue
            val a = Core.mean(images[i], common)
            val b = Core.mean(images[j], common)
            for (c in 0 until 3) {
                val ia = a.`val`[c]
                val ib = b.`val`[c]
                val fit = count / 100.0 // Allowed mismatch: 10 grey levels.
                val stay = count / 0.04 // Allowed gain change: 20 percent.
                systems[c][i][i] += fit * ia * ia + stay
                systems[c][j][j] += fit * ib * ib + stay
                systems[c][i][j] -= fit * ia * ib
                systems[c][j][i] -= fit * ia * ib
                right[c][i] += stay
                right[c][j] += stay
            }
        }
        common.release(); usable.release()
        for (c in 0 until 3) for (i in 0 until n) if (systems[c][i][i] == 0.0) { systems[c][i][i] = 1.0; right[c][i] = 1.0 }
        val gains = Array(3) { RotationSolver.solve(systems[it], right[it]) }
        return List(n) { Scalar(gains[0][it], gains[1][it], gains[2][it]) }
    }

    /**
     * Adds the frames from left to right. In each overlap the seam runs from top to bottom through the pixels where both
     * photos look most alike, so that it goes around moving objects instead of through them.
     */
    private fun findSeams(
        images: List<Mat>, masks: List<Mat>, gains: List<Scalar>, width: Int, height: Int,
        circularFrame: Int?, edgeBand: Int
    ): ByteArray {
        val labels = ByteArray(width * height)
        val shown = ByteArray(width * height * 3)
        val pixels = ByteArray(width * height * 3)
        val valid = ByteArray(width * height)
        for (k in images.indices) {
            val adjusted = Mat()
            Core.multiply(images[k], gains[k], adjusted)
            adjusted.get(0, 0, pixels)
            adjusted.release()
            masks[k].get(0, 0, valid)

            var first = width
            var last = -1
            for (y in 0 until height) for (x in 0 until width) {
                val i = y * width + x
                if (labels[i] != ZERO && valid[i] != ZERO) { first = min(first, x); last = max(last, x) }
            }
            val seam = if (last < first) null else findSeam(shown, pixels, labels, valid, width, height, first, last)
            for (y in 0 until height) for (x in 0 until width) {
                val i = y * width + x
                if (valid[i] == ZERO) continue
                if (labels[i] == ZERO || seam == null || x >= seam[y]) {
                    labels[i] = (k + 1).toByte()
                    System.arraycopy(pixels, 3 * i, shown, 3 * i, 3)
                }
            }
        }
        if (circularFrame != null) {
            masks[circularFrame].get(0, 0, valid)
            val label = (circularFrame + 1).toByte()
            for (y in 0 until height) for (x in 0 until width) {
                if ((x < edgeBand || x >= width - edgeBand) && valid[y * width + x] != ZERO) {
                    labels[y * width + x] = label
                }
            }
        }
        return labels
    }

    /** For each row, the first column that belongs to the new frame. */
    private fun findSeam(
        old: ByteArray, new: ByteArray, labels: ByteArray, valid: ByteArray, width: Int, height: Int, first: Int, last: Int
    ): IntArray {
        val n = last - first + 1
        val difference = Mat(height, n, CvType.CV_32F)
        val row = FloatArray(n)
        for (y in 0 until height) {
            for (c in 0 until n) {
                val i = y * width + first + c
                row[c] = if (labels[i] == ZERO || valid[i] == ZERO) OUTSIDE_COST else {
                    var sum = 0
                    for (k in 3 * i until 3 * i + 3) sum += abs((old[k].toInt() and 255) - (new[k].toInt() and 255))
                    // Prefer the middle of the overlap, where neither lens is at its worst.
                    val offCentre = abs(2f * c / n - 1)
                    sum + 4f + 12f * offCentre * offCentre
                }
            }
            difference.put(y, 0, row)
        }
        // Looking at small neighbourhoods keeps the seam from slipping between two mismatched details.
        Imgproc.blur(difference, difference, Size(5.0, 5.0))

        val from = Array(height) { ByteArray(n) }
        var total = FloatArray(n)
        difference.get(0, 0, total)
        for (y in 1 until height) {
            difference.get(y, 0, row)
            val next = FloatArray(n)
            for (c in 0 until n) {
                var best = total[c]
                var step = 0
                if (c > 0 && total[c - 1] < best) { best = total[c - 1]; step = -1 }
                if (c < n - 1 && total[c + 1] < best) { best = total[c + 1]; step = 1 }
                next[c] = best + row[c]
                from[y][c] = step.toByte()
            }
            total = next
        }
        difference.release()
        val seam = IntArray(height)
        var c = total.indices.minBy { total[it] }
        for (y in height - 1 downTo 0) {
            seam[y] = first + c
            c += from[y][c]
        }
        return seam
    }

    /** The largest upright rectangle without empty pixels. */
    private fun largestFilledRectangle(labels: ByteArray, width: Int, height: Int): Rect {
        val heights = IntArray(width + 1)
        val stack = IntArray(width + 1)
        var best = Rect(0, 0, 0, 0)
        var bestArea = 0L
        for (y in 0 until height) {
            var depth = 0
            for (x in 0..width) {
                if (x < width) heights[x] = if (labels[y * width + x] == ZERO) 0 else heights[x] + 1
                while (depth > 0 && heights[stack[depth - 1]] >= heights[x]) {
                    val h = heights[stack[--depth]]
                    val left = if (depth == 0) 0 else stack[depth - 1] + 1
                    val area = h.toLong() * (x - left)
                    if (area > bestArea) { bestArea = area; best = Rect(left, y - h + 1, x - left, h) }
                }
                stack[depth++] = x
            }
        }
        return best
    }

    /** Longest full-width crop, preserving the shared camera seam at both ends of a 360° view. */
    private fun largestFullWidthRectangle(labels: ByteArray, width: Int, height: Int): Rect? {
        var bestTop = 0
        var bestHeight = 0
        var runTop = 0
        var runHeight = 0
        for (y in 0 until height) {
            val full = (0 until width).all { labels[y * width + it] != ZERO }
            if (full) {
                if (runHeight == 0) runTop = y
                runHeight++
                if (runHeight > bestHeight) { bestTop = runTop; bestHeight = runHeight }
            } else runHeight = 0
        }
        return if (bestHeight > 0) Rect(0, bestTop, width, bestHeight) else null
    }

    // ---- Full-resolution rendering ----

    private fun render(frames: List<Frame>, focal: Double, layout: Layout): Mat {
        val small = layout.view
        val fullLongSide = frames.maxOf { source.longSide(it.index) }
        var zoom = fullLongSide.toDouble() / SEAM_SIZE
        val pixels = layout.crop.area() * zoom * zoom
        if (pixels > maxOutputPixels) zoom *= sqrt(maxOutputPixels / pixels)
        zoom = min(zoom, MAX_JPEG_SIDE / max(layout.crop.width, layout.crop.height))
        val view = View(
            small.left + layout.crop.x / small.scale, small.top + layout.crop.y / small.scale, small.scale * zoom,
            floor(layout.crop.width * zoom).toInt(), floor(layout.crop.height * zoom).toInt()
        )
        val frameSize = min(fullLongSide, ceil(SEAM_SIZE * zoom).toInt())

        val strips = (0 until view.width step STRIP).map { start ->
            Rect(max(0, start - MARGIN), 0, min(view.width, start + STRIP + MARGIN) - max(0, start - MARGIN), view.height)
        }
        val masks = strips.map { strip -> frames.indices.filter { usesFrame(layout, it, zoom, strip) } }
        val output = Mat(view.height, view.width, CvType.CV_8UC3)
        val loaded = HashMap<Int, Mat>()
        try {
            for ((s, strip) in strips.withIndex()) {
                progress(60 + 35 * s / strips.size, "Panorama oluşturuluyor")
                for (k in loaded.keys.toList()) if (masks.drop(s).none { k in it }) loaded.remove(k)?.release()
                val parts = masks[s].map { k ->
                    val image = loaded.getOrPut(k) { loadScaled(frames[k].index, frameSize) }
                    val warped = warp(image, frames[k], focal, view, strip.x, strip.width, null)
                    val balanced = Mat()
                    warped.convertTo(balanced, CvType.CV_32F)
                    warped.release()
                    Core.multiply(balanced, layout.gains[k], balanced)
                    balanced to frameMask(layout, k, zoom, strip)
                }
                val blended = blend(parts)
                val start = s * STRIP
                val width = min(STRIP, view.width - start)
                val from = blended.submat(0, view.height, start - strip.x, start - strip.x + width)
                val to = output.submat(0, view.height, start, start + width)
                from.convertTo(to, CvType.CV_8U)
                from.release(); to.release(); blended.release()
            }
            return output
        } catch (e: Throwable) {
            output.release()
            throw e
        } finally {
            loaded.values.forEach { it.release() }
        }
    }

    /** Whether any label pixel of frame [k] can influence the strip. */
    private fun usesFrame(layout: Layout, k: Int, zoom: Double, strip: Rect): Boolean {
        val left = (layout.crop.x + floor(strip.x / zoom).toInt() - 1).coerceAtLeast(0)
        val right = (layout.crop.x + ceil((strip.x + strip.width) / zoom).toInt() + 1).coerceAtMost(layout.labels.cols())
        val part = layout.labels.submat(layout.crop.y, layout.crop.y + layout.crop.height, left, right)
        val mask = Mat()
        Core.compare(part, Scalar(k + 1.0), mask, Core.CMP_EQ)
        val used = Core.countNonZero(mask) > 0
        part.release(); mask.release()
        return used
    }

    /** The frame's area in the seam plan, enlarged to the strip. All frames' masks add up to one at every pixel. */
    private fun frameMask(layout: Layout, k: Int, zoom: Double, strip: Rect): Mat {
        val mask = Mat()
        Core.compare(layout.labels, Scalar(k + 1.0), mask, Core.CMP_EQ)
        mask.convertTo(mask, CvType.CV_32F, 1 / 255.0)
        val transform = Mat(2, 3, CvType.CV_64F)
        transform.put(
            0, 0,
            1 / zoom, 0.0, layout.crop.x + (strip.x + 0.5) / zoom - 0.5,
            0.0, 1 / zoom, layout.crop.y + 0.5 / zoom - 0.5
        )
        val result = Mat()
        Imgproc.warpAffine(
            mask, result, transform, Size(strip.width.toDouble(), strip.height.toDouble()),
            Imgproc.INTER_LINEAR or Imgproc.WARP_INVERSE_MAP, Core.BORDER_REPLICATE
        )
        mask.release(); transform.release()
        return result
    }

    /** Multi-band blending: coarse tones fade over a wide area, fine detail switches sharply. Releases [parts]. */
    private fun blend(parts: List<Pair<Mat, Mat>>): Mat {
        if (parts.size == 1) {
            parts[0].second.release()
            return parts[0].first
        }
        val sums = arrayOfNulls<Mat>(LEVELS + 1)
        val weights = arrayOfNulls<Mat>(LEVELS + 1)
        for ((image, mask) in parts) {
            var current = image
            var weight = mask
            for (level in 0..LEVELS) {
                val detail: Mat
                var smaller: Mat? = null
                if (level < LEVELS) {
                    smaller = Mat()
                    Imgproc.pyrDown(current, smaller)
                    detail = Mat()
                    Imgproc.pyrUp(smaller, detail, current.size())
                    Core.subtract(current, detail, detail)
                    current.release()
                } else detail = current

                val weight3 = Mat()
                Core.merge(listOf(weight, weight, weight), weight3)
                Core.multiply(detail, weight3, detail)
                weight3.release()
                val nextWeight = if (level < LEVELS) Mat().also { Imgproc.pyrDown(weight, it) } else null
                val sum = sums[level]
                if (sum == null) {
                    sums[level] = detail
                    weights[level] = weight
                } else {
                    Core.add(sum, detail, sum)
                    Core.add(weights[level], weight, weights[level])
                    detail.release()
                    weight.release()
                }
                if (smaller != null && nextWeight != null) { current = smaller; weight = nextWeight }
            }
        }
        var result: Mat? = null
        for (level in LEVELS downTo 0) {
            val sum = sums[level]!!
            val weight = weights[level]!!
            Core.add(weight, Scalar(1e-5), weight)
            val weight3 = Mat()
            Core.merge(listOf(weight, weight, weight), weight3)
            Core.divide(sum, weight3, sum)
            weight.release(); weight3.release()
            val coarser = result
            if (coarser != null) {
                val enlarged = Mat()
                Imgproc.pyrUp(coarser, enlarged, sum.size())
                Core.add(sum, enlarged, sum)
                enlarged.release(); coarser.release()
            }
            result = sum
        }
        return result!!
    }

    private companion object {
        const val WORK_SIZE = 1600
        const val SEAM_SIZE = 640
        const val MAX_FEATURES = 2000
        const val MAX_SLOPE = 2.0
        const val MAX_DISAGREEMENT = 0.12 // Radians, about 7 degrees: small errors add up along the chain.
        const val MAX_JPEG_SIDE = 65000.0
        const val OUTSIDE_COST = 2000f
        const val ZERO: Byte = 0

        const val LEVELS = 5
        const val STRIP = 640 // STRIP and MARGIN are multiples of 2^LEVELS so that all strips share one pyramid grid.
        const val MARGIN = 192
    }
}
