package online.surveykit.scan.core

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Builds the cloud from depth frames. The phone's idea of its own position drifts by centimetres, so on
 * returning to a place the same surface would be stored twice. Each frame is therefore first fitted to what is
 * already there. Points the camera can see through are removed on the way.
 *
 * [flatFloor] adds the knowledge that the floor is one level plane, which stops drift in height. It must stay off
 * on terrain, where it would flatten what is not flat.
 */
class Fusion(val cloud: VoxelCloud, private val align: Boolean = true, private val flatFloor: Boolean = false) {
    /** Turn about the vertical and shift from tracked to cloud coordinates. Tilt is not touched, gravity gives it exactly. */
    var yaw = 0f
        private set
    val shift = FloatArray(3)
    /** Points removed because the camera saw through them. */
    var removed = 0
        private set

    private val grid = MomentGrid(0.12f)
    private val fit = PlaneFit(grid)
    private var frames = 0
    private var cursor = 0
    private val heights = FloatArray(LEVELS)
    private var floor = Float.NaN
    private var highest = -Float.MAX_VALUE

    /** Size of the present correction in metres, for display. */
    val correction get() = sqrt(shift[0] * shift[0] + shift[1] * shift[1] + shift[2] * shift[2])

    /** Column-major [pose] as tracked -> pose in the cloud. */
    fun correct(pose: FloatArray): FloatArray {
        val c = cos(yaw); val s = sin(yaw)
        val out = pose.copyOf()
        for (col in 0..3) {
            val x = pose[col * 4]; val z = pose[col * 4 + 2]
            out[col * 4] = c * x + s * z
            out[col * 4 + 2] = -s * x + c * z
        }
        for (i in 0..2) out[12 + i] += shift[i]
        return out
    }

    /** The inverse of the correction as a column-major matrix: cloud -> tracked coordinates. */
    fun inverse(): FloatArray {
        val c = cos(yaw); val s = sin(yaw)
        val (tx, ty, tz) = shift
        return floatArrayOf(c, 0f, s, 0f, 0f, 1f, 0f, 0f, -s, 0f, c, 0f, -(c * tx - s * tz), -ty, -(s * tx + c * tz), 1f)
    }

    fun integrate(frameId: Int, d: DepthFrame, c: ColorFrame, pose: FloatArray, minConfidence: Int, minRange: Float, maxRange: Float) {
        if (align && frames > AGE) repeat(2) { alignTo(d, pose, minConfidence, minRange, maxRange) }
        val corrected = correct(pose)
        grid.now = frames
        DepthProjector.integrate(cloud, frameId, d, c, corrected, minConfidence, minRange, maxRange) { x, y, z, w ->
            grid.add(x, y, z, w)
            val level = (y / LEVEL + LEVELS / 2).toInt()
            if (level in 0 until LEVELS) heights[level] += 1f
        }
        highest = maxOf(highest, corrected[13])
        if (flatFloor && frames % AGE == AGE - 1) findFloor()
        carve(d, corrected, minConfidence, minRange, maxRange)
        frames++
    }

    /** One damped least squares step of the correction towards the surfaces already stored. */
    private fun alignTo(d: DepthFrame, pose: FloatArray, minConfidence: Int, minRange: Float, maxRange: Float) {
        // Over a few seconds the tracking is better than any fit, so only older surfaces count.
        fit.newest = frames - AGE
        val p = correct(pose)
        val step = maxOf(1, sqrt(d.width * d.height / SAMPLES).toInt())
        val a = Array(4) { DoubleArray(5) }
        val j = DoubleArray(4)
        var floorSum = 0.0
        var floorWeight = 0.0
        var floorCount = 0
        var total = 0
        var matched = 0
        var sum = 0.0
        for (py in step / 2 until d.height step step) for (px in step / 2 until d.width step step) {
            val z = DepthProjector.reliableDepth(d, px, py, minConfidence)
            if (z < minRange || z > maxRange) continue
            total++
            val x = (px + 0.5f - d.cx) * z / d.fx
            val y = (d.cy - py - 0.5f) * z / d.fy
            val rx = p[0] * x + p[4] * y - p[8] * z
            val ry = p[1] * x + p[5] * y - p[9] * z
            val rz = p[2] * x + p[6] * y - p[10] * z
            val up = ry + p[13] - floor // NaN without a floor
            if (abs(up) < FLOOR_REACH) {
                val t = 1 - (up / FLOOR_REACH) * (up / FLOOR_REACH)
                floorSum += t * up
                floorWeight += t.toDouble()
                floorCount++
            }
            fit.at(rx + p[12], ry + p[13], rz + p[14])
            val r = fit.distance
            if (fit.bend > MAX_BEND || abs(r) > REACH) continue
            matched++
            val n = fit.normal
            val far = r / REACH
            val w = (1 - fit.bend / MAX_BEND) * (1 - far * far) * (1 - far * far) / (z * z).coerceAtLeast(1f).toDouble()
            j[0] = n[0].toDouble(); j[1] = n[1].toDouble(); j[2] = n[2].toDouble()
            j[3] = (n[0] * rz - n[2] * rx).toDouble()
            for (u in 0..3) { for (v in u..3) a[u][v] += w * j[u] * j[v]; a[u][4] += w * j[u] * r }
            sum += w
        }
        val fits = matched >= 100 && matched >= total * 0.4f // otherwise mostly new ground, nothing to fit to
        val onFloor = floorCount >= 100 && floorCount >= total * 0.15f
        if (!fits && !onFloor) return
        if (!fits) { for (row in a) row.fill(0.0); sum = 1.0 }
        if (onFloor) {
            a[1][1] += FLOOR_WEIGHT * sum
            a[1][4] -= FLOOR_WEIGHT * sum * floorSum / floorWeight
        }
        for (u in 0..3) { a[u][u] += DAMPING * sum; for (v in 0 until u) a[u][v] = a[v][u] }
        val s = solve(a) ?: return
        val k = minOf(1.0, 0.02 / maxOf(1e-9, sqrt(s[0] * s[0] + s[1] * s[1] + s[2] * s[2])), 0.01 / maxOf(1e-9, abs(s[3])))
        turnAround(p[12], p[14], (s[3] * k).toFloat())
        for (i in 0..2) shift[i] += (s[i] * k).toFloat()
    }

    /** The lowest distinct level, with next to nothing below it and well under the phone. */
    private fun findFloor() {
        fun window(i: Int) = heights[i - 1] + heights[i] + heights[i + 1]
        val total = heights.sum()
        var below = 0f
        for (i in 8 until LEVELS - 8) {
            below += heights[i - 8]
            if (below > total * 0.03f || (i - LEVELS / 2) * LEVEL > highest - FLOOR_BELOW_PHONE) return
            val n = window(i)
            // Walls fill all levels evenly, a floor stands out.
            if (n < total * 0.04f || n < window(i + 1) || n < window(i - 1) || n < 3 * window(i + 7)) continue
            val y = ((heights[i - 1] * (i - 0.5f) + heights[i] * (i + 0.5f) + heights[i + 1] * (i + 1.5f)) / n - LEVELS / 2) * LEVEL
            // Once found it stays put, unless a clearly lower one turns up.
            if (floor.isNaN() || y < floor - 0.2f) floor = y
            return
        }
    }

    /** Adds a turn about the vertical through (cx, cz). */
    private fun turnAround(cx: Float, cz: Float, angle: Float) {
        val c = cos(angle); val s = sin(angle)
        val x = shift[0] - cx; val z = shift[2] - cz
        shift[0] = c * x + s * z + cx
        shift[2] = -s * x + c * z + cz
        yaw += angle
    }

    private fun solve(a: Array<DoubleArray>): DoubleArray? {
        for (i in 0..3) {
            val p = (i..3).maxByOrNull { abs(a[it][i]) }!!
            if (abs(a[p][i]) < 1e-12) return null
            val t = a[i]; a[i] = a[p]; a[p] = t
            for (r in 0..3) if (r != i) {
                val f = a[r][i] / a[i][i]
                for (c in i..4) a[r][c] -= f * a[i][c]
            }
        }
        return DoubleArray(4) { a[it][4] / a[it][it] }
    }

    /** Checks a part of the cloud per frame; the whole of it comes up within a second or so. */
    private fun carve(d: DepthFrame, p: FloatArray, minConfidence: Int, minRange: Float, maxRange: Float) {
        repeat(minOf(CARVE, cloud.size)) {
            if (cursor >= cloud.size) cursor = 0
            val i = cursor++
            if (cloud.hits(i) == 0) return@repeat
            val x = cloud.x(i) - p[12]; val y = cloud.y(i) - p[13]; val w = cloud.z(i) - p[14]
            val z = -(p[8] * x + p[9] * y + p[10] * w)
            if (z < minRange || z > maxRange) return@repeat
            val px = (d.cx + (p[0] * x + p[1] * y + p[2] * w) * d.fx / z).toInt()
            val py = (d.cy - (p[4] * x + p[5] * y + p[6] * w) * d.fy / z).toInt()
            if (px < 1 || py < 1 || px >= d.width - 1 || py >= d.height - 1) return@repeat
            // Everything around must lie clearly behind, so that thin objects and edges survive.
            val behind = z + 0.06f + 0.03f * z * z
            for (dy in -1..1) for (dx in -1..1) if (DepthProjector.reliableDepth(d, px + dx, py + dy, minConfidence) < behind) return@repeat
            if (cloud.miss(i)) removed++
        }
    }

    private companion object {
        const val AGE = 40
        const val SAMPLES = 1500f
        const val REACH = 0.15f
        const val MAX_BEND = 0.1f
        const val DAMPING = 0.15
        const val CARVE = 150_000
        const val LEVEL = 0.02f
        const val LEVELS = 1000 // 10 m up and down
        const val FLOOR_BELOW_PHONE = 0.9f
        const val FLOOR_REACH = 0.12f
        const val FLOOR_WEIGHT = 2.0
    }
}
