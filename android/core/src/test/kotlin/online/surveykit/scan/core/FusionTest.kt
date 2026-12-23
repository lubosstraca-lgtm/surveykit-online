package online.surveykit.scan.core

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Random
import kotlin.math.*

/** A simulated phone walking twice around a furnished 5 x 4 m room. */
class FusionTest {
    private val w = 160; private val h = 90; private val f = 120f
    // x0,y0,z0,x1,y1,z1; the first is the room seen from inside.
    private val boxes = listOf(
        floatArrayOf(-2.5f, 0f, -2f, 2.5f, 2.6f, 2f), floatArrayOf(-.6f, 0f, -.4f, .6f, .75f, .4f),
        floatArrayOf(1.7f, 0f, -1f, 2.5f, .9f, 1f), floatArrayOf(-2.5f, 0f, 1.2f, -1.2f, 1.9f, 2f))
    private val color = Plane(ByteBuffer.allocateDirect(64).apply { for (i in 0 until 64) put(i, 128.toByte()) }, 8, 1).let { ColorFrame(8, 8, it, it, it, floatArrayOf(0f, 0f, 8f, 0f, 0f, 8f)) }

    private fun ray(o: FloatArray, d: FloatArray): Float {
        var best = Float.MAX_VALUE
        for ((n, b) in boxes.withIndex()) {
            var t0 = 0f; var t1 = Float.MAX_VALUE
            for (a in 0..2) { val i = 1 / d[a]; val p = (b[a] - o[a]) * i; val q = (b[a + 3] - o[a]) * i; t0 = max(t0, min(p, q)); t1 = min(t1, max(p, q)) }
            if (n == 0) best = t1 else if (t0 <= t1 && t0 > 0) best = min(best, t0)
        }
        return best
    }

    private fun pose(yaw: Float, pitch: Float, x: Float, y: Float, z: Float): FloatArray {
        val c = cos(yaw); val s = sin(yaw); val cp = cos(pitch); val sp = sin(pitch)
        return floatArrayOf(c, 0f, -s, 0f, s * sp, cp, c * sp, 0f, s * cp, -sp, c * cp, 0f, x, y, z, 1f)
    }

    private fun shoot(p: FloatArray, rnd: Random, bias: Float, blob: Boolean): DepthFrame {
        val d = ByteBuffer.allocateDirect(w * h * 2).order(ByteOrder.LITTLE_ENDIAN); val k = ByteBuffer.allocateDirect(w * h)
        val o = floatArrayOf(p[12], p[13], p[14])
        for (y in 0 until h) for (x in 0 until w) {
            val a = (x + .5f - w / 2) / f; val b = (h / 2 - y - .5f) / f
            var z = ray(o, FloatArray(3) { p[it] * a + p[4 + it] * b - p[8 + it] })
            z += bias * z * z + .003f * z * z * rnd.nextGaussian().toFloat()
            if (blob && x in 70..90 && y in 30..50) z *= .6f
            d.putShort(y * w * 2 + x * 2, (z * 1000).toInt().toShort()); k.put(y * w + x, 230.toByte())
        }
        return DepthFrame(w, h, Plane(d, w * 2, 2), Plane(k, w, 1), f, f, w / 2f, h / 2f)
    }

    private class Result(val rms: Float, val bad: Int, val fusion: Fusion, val ms: Double, val floor: Float, val layer: Float)

    private fun walk(align: Boolean, drift: Float, blobs: Boolean = false, flat: Boolean = false): Result {
        val fusion = Fusion(VoxelCloud(.01f), align, flat); val rnd = Random(5); val n = 260; var ns = 0L; var bias = 0f
        for (i in 0 until n) {
            val a = i / 130f * 2 * PI.toFloat() // two rounds
            bias = bias * .9f + .002f * rnd.nextGaussian().toFloat()
            val x = 1.3f * cos(a); val z = 1.15f * sin(a); val yaw = -a - PI.toFloat() / 2 + .8f * sin(a * 3); val pitch = -.45f + .25f * sin(a * 5)
            val real = pose(yaw, pitch, x, 1.4f, z)
            val g = drift * i / n
            val tracked = pose(yaw + .3f * g, pitch, x + g, 1.4f - .7f * g, z + .5f * g)
            val frame = shoot(real, rnd, bias, blobs && i in 20..24)
            val t = System.nanoTime(); fusion.integrate(i, frame, color, tracked, 128, .2f, 4f); ns += System.nanoTime() - t
        }
        var s = 0.0; var c = 0; var bad = 0; var fs = 0.0; var fc = 0; val cells = HashMap<Int, DoubleArray>()
        fusion.cloud.view().forEach(null) { _, x, y, z ->
            val e = distance(x, y, z)
            if (e > .15f) bad++ else { s += e * e; c++ }
            if (abs(y) < .2f && abs(x) < 2 && z < 1 && z > -1.7f && hypot(x, z) > .9f && x < 1.5f) { fs += y * y; fc++; cells.getOrPut((x * 5 + 50).toInt() * 100 + (z * 5 + 50).toInt()) { DoubleArray(3) }.let { it[0] += 1.0; it[1] += y.toDouble(); it[2] += y.toDouble() * y } }
        }
        return Result(sqrt(s / c).toFloat(), bad, fusion, ns / 1e6 / n, sqrt(fs / fc).toFloat(), sqrt(cells.values.sumOf { it[2] - it[1] * it[1] / it[0] } / fc).toFloat())
    }

    private fun distance(x: Float, y: Float, z: Float): Float {
        var best = Float.MAX_VALUE
        for ((n, b) in boxes.withIndex()) {
            val o = maxOf(max(b[0] - x, x - b[3]), max(b[1] - y, y - b[4]), max(b[2] - z, z - b[5]))
            best = min(best, if (n == 0 || o < 0) abs(o) else { val dx = maxOf(b[0] - x, 0f, x - b[3]); val dy = maxOf(b[1] - y, 0f, y - b[4]); val dz = maxOf(b[2] - z, 0f, z - b[5]); sqrt(dx * dx + dy * dy + dz * dz) })
        }
        return best
    }

    @Test fun alignmentRemovesDrift() {
        val r = listOf(Triple(false, 0f, false), Triple(true, 0f, false), Triple(false, .15f, false), Triple(true, .15f, false), Triple(true, .15f, true))
            .parallelStream().map { (a, d, f) -> walk(a, d, flat = f).also { println("FUSION align=$a drift=$d flat=$f: rms %.1f mm, floor %.1f mm, floor thickness %.1f mm, bad %d, %d points, correction %.3f m, %.1f ms".format(it.rms * 1000, it.floor * 1000, it.layer * 1000, it.bad, it.fusion.cloud.confirmed, it.fusion.correction, it.ms)) } }.toList()
        assertTrue(r[1].rms < r[0].rms * 1.1f && r[1].layer < r[0].layer * 1.1f) // no harm without drift
        assertTrue(r[3].rms < r[2].rms * .5f && r[3].layer < r[2].layer * .4f)
        assertTrue(r[4].floor < .012f)
    }

    @Test fun seenThroughBlobsDisappear() {
        val v = walk(true, 0f, blobs = true)
        println("FUSION blobs: left ${v.bad}, removed ${v.fusion.removed}, rms ${v.rms * 1000}")
        assertTrue(v.fusion.removed > 300); assertTrue(v.bad < v.fusion.removed / 10)
    }

    @Test fun inverseUndoesCorrection() {
        val fu = walk(true, .15f).fusion; val p = pose(.3f, .2f, 1f, 2f, 3f); val q = fu.correct(p); val m = fu.inverse()
        for (i in 0..2) assertEquals(p[12 + i], m[i] * q[12] + m[4 + i] * q[13] + m[8 + i] * q[14] + m[12 + i], 1e-4f)
    }
}
