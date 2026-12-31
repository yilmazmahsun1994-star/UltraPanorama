package com.ultrapanorama.app.stitch

import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import java.util.Random
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/*
 * Camera geometry for frames taken by turning the phone on the spot.
 *
 * Matrices are 3x3, row-major DoubleArrays. A frame's rotation maps camera rays (x right, y down, z forward) to world
 * rays. Image points are measured in pixels from the image centre at the feature-detection scale, so the ray of a point
 * is (x, y, focal).
 */

internal fun mul(a: DoubleArray, b: DoubleArray) = DoubleArray(9) { i ->
    val r = i / 3 * 3
    val c = i % 3
    a[r] * b[c] + a[r + 1] * b[c + 3] + a[r + 2] * b[c + 6]
}

internal fun transpose(a: DoubleArray) = doubleArrayOf(a[0], a[3], a[6], a[1], a[4], a[7], a[2], a[5], a[8])

internal fun identity() = doubleArrayOf(1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0)

internal fun cross(a: DoubleArray, b: DoubleArray) =
    doubleArrayOf(a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2], a[0] * b[1] - a[1] * b[0])

internal fun dot(a: DoubleArray, b: DoubleArray) = a[0] * b[0] + a[1] * b[1] + a[2] * b[2]

internal fun normalize(a: DoubleArray): DoubleArray {
    val n = sqrt(dot(a, a))
    return doubleArrayOf(a[0] / n, a[1] / n, a[2] / n)
}

internal fun column(a: DoubleArray, c: Int) = doubleArrayOf(a[c], a[c + 3], a[c + 6])

/** The turn, in radians, that takes one rotation to the other. */
internal fun angleBetween(a: DoubleArray, b: DoubleArray): Double {
    val r = mul(transpose(a), b)
    return acos(((r[0] + r[4] + r[8] - 1) / 2).coerceIn(-1.0, 1.0))
}

/** Rotation matrix of a rotation vector (axis times angle in radians). */
internal fun rotationOf(x: Double, y: Double, z: Double): DoubleArray {
    val angle = sqrt(x * x + y * y + z * z)
    if (angle < 1e-12) return doubleArrayOf(1.0, -z, y, z, 1.0, -x, -y, x, 1.0)
    val (kx, ky, kz) = doubleArrayOf(x / angle, y / angle, z / angle)
    val s = sin(angle)
    val c = cos(angle)
    val v = 1 - c
    return doubleArrayOf(
        c + kx * kx * v, kx * ky * v - kz * s, kx * kz * v + ky * s,
        ky * kx * v + kz * s, c + ky * ky * v, ky * kz * v - kx * s,
        kz * kx * v - ky * s, kz * ky * v + kx * s, c + kz * kz * v
    )
}

/** Matched points of frames [a] and [b]; row k of [points] is (xa, ya, xb, yb). */
internal class PairMatches(val a: Int, val b: Int, val points: Array<DoubleArray>) {
    /** Maps rays of frame b to rays of frame a. */
    var relative = identity()
    var inliers: List<DoubleArray> = emptyList()

    /** The Brown & Lowe test for telling a real overlap from chance matches. */
    val isReliable get() = inliers.size >= MIN_INLIERS && inliers.size > 5.9 + 0.22 * points.size

    companion object { const val MIN_INLIERS = 15 }
}

internal class RansacResult(val rotation: DoubleArray, val inliers: List<DoubleArray>, val cost: Double)

internal object RotationSolver {
    private const val RANSAC_THRESHOLD = 6.0
    private const val FINAL_THRESHOLD = 3.0
    private const val HUBER = 1.5

    /** Pixel distance between point b of the match and the projection of point a into frame b. */
    private fun project(rBtoA: DoubleArray, focal: Double, p: DoubleArray, out: DoubleArray): Boolean {
        val z = rBtoA[2] * p[0] + rBtoA[5] * p[1] + rBtoA[8] * focal
        if (z < 0.05 * focal) return false
        out[0] = focal * (rBtoA[0] * p[0] + rBtoA[3] * p[1] + rBtoA[6] * focal) / z - p[2]
        out[1] = focal * (rBtoA[1] * p[0] + rBtoA[4] * p[1] + rBtoA[7] * focal) / z - p[3]
        return true
    }

    private fun error(rBtoA: DoubleArray, focal: Double, p: DoubleArray, tmp: DoubleArray) =
        if (project(rBtoA, focal, p, tmp)) hypot(tmp[0], tmp[1]) else Double.MAX_VALUE

    /** Finds the rotation most matches agree on. Two matches determine a candidate exactly. */
    fun ransac(points: Array<DoubleArray>, focal: Double, seed: Long): RansacResult? {
        if (points.size < 4) return null
        val random = Random(seed)
        val tmp = DoubleArray(2)
        val limit = RANSAC_THRESHOLD * RANSAC_THRESHOLD
        var best: DoubleArray? = null
        var bestCost = Double.MAX_VALUE
        var iterations = 1000
        var i = 0
        while (i++ < iterations) {
            val p = points[random.nextInt(points.size)]
            val q = points[random.nextInt(points.size)]
            if (hypot(p[0] - q[0], p[1] - q[1]) < 20 || hypot(p[2] - q[2], p[3] - q[3]) < 20) continue
            val candidate = mul(
                basis(doubleArrayOf(p[0], p[1], focal), doubleArrayOf(q[0], q[1], focal)),
                transpose(basis(doubleArrayOf(p[2], p[3], focal), doubleArrayOf(q[2], q[3], focal)))
            )
            var cost = 0.0
            var count = 0
            for (m in points) {
                val e = error(candidate, focal, m, tmp)
                if (e < RANSAC_THRESHOLD) { cost += e * e; count++ } else cost += limit
                if (cost >= bestCost) break
            }
            if (cost < bestCost) {
                bestCost = cost
                best = candidate
                // Enough tries to have drawn two correct matches with 99.9 percent certainty.
                val ratio = count.toDouble() / points.size
                val needed = ln(0.001) / ln(1 - (ratio * ratio).coerceIn(1e-4, 0.999))
                iterations = min(iterations, needed.toInt() + 30)
            }
        }
        val rotation = best ?: return null
        return RansacResult(rotation, points.filter { error(rotation, focal, it, tmp) < RANSAC_THRESHOLD }, bestCost)
    }

    /** Orthonormal axes attached to two rays, as matrix columns. */
    private fun basis(p: DoubleArray, q: DoubleArray): DoubleArray {
        val a = normalize(p)
        val b = normalize(q)
        val u = normalize(doubleArrayOf(a[0] + b[0], a[1] + b[1], a[2] + b[2]))
        val w = normalize(cross(a, b))
        val v = cross(w, u)
        return doubleArrayOf(u[0], v[0], w[0], u[1], v[1], w[1], u[2], v[2], w[2])
    }

    /**
     * Refines all rotations and the shared focal length together (Levenberg-Marquardt with a Huber loss).
     * [rotations] is updated in place; the refined focal length is returned.
     */
    fun bundleAdjust(rotations: Array<DoubleArray>, pairs: List<PairMatches>, startFocal: Double, focalHint: Double?): Double {
        var focal = startFocal
        for (round in 0 until 2) {
            focal = optimize(rotations, pairs, focal, focalHint)
            // Re-select matches with the refined geometry; the first pass used a rough focal length.
            val tmp = DoubleArray(2)
            for (pair in pairs) {
                val r = mul(transpose(rotations[pair.a]), rotations[pair.b])
                val kept = pair.points.filter { error(r, focal, it, tmp) < FINAL_THRESHOLD }
                if (kept.size >= PairMatches.MIN_INLIERS) pair.inliers = kept
            }
        }
        return optimize(rotations, pairs, focal, focalHint)
    }

    private fun optimize(rotations: Array<DoubleArray>, pairs: List<PairMatches>, startFocal: Double, hint: Double?): Double {
        val n = rotations.size
        val size = 3 * n + 1
        var focal = startFocal
        var damping = 1e-3
        // The lens data is only a rough guide, so it weighs far less than the matches.
        val priorWeight = if (hint == null) 0.0 else 20.0

        fun cost(rs: Array<DoubleArray>, f: Double): Double {
            val tmp = DoubleArray(2)
            var sum = 0.0
            for (pair in pairs) {
                val r = mul(transpose(rs[pair.a]), rs[pair.b])
                for (p in pair.inliers) {
                    val e = min(error(r, f, p, tmp), 1e4)
                    sum += if (e < HUBER) e * e else HUBER * (2 * e - HUBER)
                }
            }
            if (hint != null) { val d = priorWeight * ln(f / hint); sum += d * d }
            return sum
        }

        var current = cost(rotations, focal)
        for (iteration in 0 until 40) {
            val h = Array(size) { DoubleArray(size) }
            val g = DoubleArray(size)
            val step = 1e-6
            val base = DoubleArray(2)
            val moved = DoubleArray(2)
            val jac = Array(2) { DoubleArray(7) }
            for (pair in pairs) {
                val ra = rotations[pair.a]
                val rb = rotations[pair.b]
                val r = mul(transpose(ra), rb)
                val variants = Array(6) { k ->
                    val d = rotationOf(if (k % 3 == 0) step else 0.0, if (k % 3 == 1) step else 0.0, if (k % 3 == 2) step else 0.0)
                    if (k < 3) mul(transpose(mul(ra, d)), rb) else mul(transpose(ra), mul(rb, d))
                }
                val index = IntArray(7) { if (it < 3) 3 * pair.a + it else if (it < 6) 3 * pair.b + it - 3 else size - 1 }
                for (p in pair.inliers) {
                    if (!project(r, focal, p, base)) continue
                    val e = hypot(base[0], base[1])
                    val weight = if (e < HUBER) 1.0 else HUBER / e
                    for (k in 0 until 7) {
                        // The last parameter is the logarithm of the focal length.
                        if (k < 6) project(variants[k], focal, p, moved) else project(r, focal * (1 + step), p, moved)
                        jac[0][k] = (moved[0] - base[0]) / step
                        jac[1][k] = (moved[1] - base[1]) / step
                    }
                    for (row in 0 until 2) for (i in 0 until 7) {
                        val wi = weight * jac[row][i]
                        g[index[i]] -= wi * base[row]
                        for (j in 0 until 7) h[index[i]][index[j]] += wi * jac[row][j]
                    }
                }
            }
            if (hint != null) {
                h[size - 1][size - 1] += priorWeight * priorWeight
                g[size - 1] -= priorWeight * priorWeight * ln(focal / hint)
            }

            var improved = false
            var previous = current
            for (attempt in 0 until 8) {
                val damped = Array(size) { i -> h[i].copyOf().also { it[i] += damping * h[i][i] + 1e-6 } }
                val delta = solve(damped, g)
                val candidate = Array(n) { i -> mul(rotations[i], rotationOf(delta[3 * i], delta[3 * i + 1], delta[3 * i + 2])) }
                val candidateFocal = focal * Math.exp(delta[size - 1].coerceIn(-0.2, 0.2))
                val next = cost(candidate, candidateFocal)
                if (next < current) {
                    previous = current
                    current = next
                    candidate.copyInto(rotations)
                    focal = candidateFocal
                    damping = maxOf(damping / 5, 1e-9)
                    improved = true
                    break
                }
                damping *= 5
            }
            if (!improved || previous - current < 1e-7 * previous) break
        }
        return focal
    }

    /** Solves the symmetric linear system [a] x = [b]. */
    fun solve(a: Array<DoubleArray>, b: DoubleArray): DoubleArray {
        val n = b.size
        val left = Mat(n, n, CvType.CV_64F)
        val right = Mat(n, 1, CvType.CV_64F)
        val x = Mat()
        for (i in 0 until n) left.put(i, 0, *a[i])
        right.put(0, 0, *b)
        if (!Core.solve(left, right, x, Core.DECOMP_CHOLESKY)) Core.solve(left, right, x, Core.DECOMP_SVD)
        val result = DoubleArray(n)
        x.get(0, 0, result)
        left.release(); right.release(); x.release()
        return result
    }

    /** Turns the whole scene so that the horizon is level and the middle of the sweep faces forward. */
    fun straighten(rotations: Array<DoubleArray>) {
        val down = levelDown(rotations)
        val forward = DoubleArray(3)
        for (r in rotations) { val z = column(r, 2); for (k in 0 until 3) forward[k] += z[k] }
        var along = dot(forward, down)
        var flat = doubleArrayOf(forward[0] - along * down[0], forward[1] - along * down[1], forward[2] - along * down[2])
        if (sqrt(dot(flat, flat)) < 1e-3) { // A full circle has no middle; any frame will do.
            val z = column(rotations[0], 2)
            along = dot(z, down)
            flat = doubleArrayOf(z[0] - along * down[0], z[1] - along * down[1], z[2] - along * down[2])
        }
        val z = normalize(flat)
        val x = cross(down, z)
        val align = doubleArrayOf(x[0], x[1], x[2], down[0], down[1], down[2], z[0], z[1], z[2])
        for (i in rotations.indices) rotations[i] = mul(align, rotations[i])
    }

    /**
     * Sideways axes of a level camera stay horizontal however far it turns or tilts, so "down" is the direction they
     * vary in least. Without enough turning that is ambiguous and the frames' own average "down" is used.
     */
    private fun levelDown(rotations: Array<DoubleArray>): DoubleArray {
        val average = DoubleArray(3)
        val scatter = Mat.zeros(3, 3, CvType.CV_64F)
        val sums = DoubleArray(9)
        for (r in rotations) {
            val x = column(r, 0)
            val y = column(r, 1)
            for (i in 0 until 3) { average[i] += y[i]; for (j in 0 until 3) sums[3 * i + j] += x[i] * x[j] }
        }
        scatter.put(0, 0, *sums)
        val values = Mat()
        val vectors = Mat()
        Core.eigen(scatter, values, vectors) // Descending order, eigenvectors in rows.
        val middle = values.get(1, 0)[0]
        val smallest = abs(values.get(2, 0)[0])
        val v = DoubleArray(3)
        vectors.get(2, 0, v)
        scatter.release(); values.release(); vectors.release()
        val mean = normalize(average)
        if (middle < 0.02 * rotations.size || middle < 10 * smallest || abs(dot(v, mean)) < 0.7) return mean
        return if (dot(v, mean) < 0) doubleArrayOf(-v[0], -v[1], -v[2]) else v
    }
}
