package online.surveykit.scan.core

import nu.pattern.OpenCV
import org.junit.Assert.*
import org.junit.Test
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.imgcodecs.Imgcodecs
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.Random
import java.util.stream.IntStream
import kotlin.math.*

/** Renders photos and depth images of a furnished room with one plain wall, then lets the tracking drift. */
class PhotoRefinerTest {
    private val boxes = listOf(
        floatArrayOf(-2.5f, 0f, -2f, 2.5f, 2.6f, 2f), floatArrayOf(-.6f, 0f, -.4f, .6f, .75f, .4f),
        floatArrayOf(1.7f, 0f, -1f, 2.5f, .9f, 1f), floatArrayOf(-2.5f, 0f, 1.2f, -1.2f, 1.9f, 2f))
    private val table = FloatArray(1 shl 16).also { t -> val r = Random(1); for (i in t.indices) t[i] = r.nextFloat() }

    private fun noise(x: Float, y: Float, s: Int): Float {
        val a = floor(x).toInt(); val b = floor(y).toInt(); val u = x - a; val v = y - b
        fun at(i: Int, j: Int) = table[(i * 7919 + j * 104729 + s * 31337) and 0xFFFF]
        val p = u * u * (3 - 2 * u); val q = v * v * (3 - 2 * v)
        return (at(a, b) * (1 - p) + at(a + 1, b) * p) * (1 - q) + (at(a, b + 1) * (1 - p) + at(a + 1, b + 1) * p) * q
    }

    private var hit = 0; private var side = 0
    private fun ray(o: FloatArray, dx: Float, dy: Float, dz: Float, info: IntArray?): Float {
        var best = Float.MAX_VALUE
        val d = floatArrayOf(dx, dy, dz)
        for ((n, b) in boxes.withIndex()) {
            var t0 = 0f; var t1 = Float.MAX_VALUE; var s0 = 0; var s1 = 0
            for (a in 0..2) { val i = 1 / d[a]; val p = (b[a] - o[a]) * i; val q = (b[a + 3] - o[a]) * i; if (min(p, q) > t0) { t0 = min(p, q); s0 = a }; if (max(p, q) < t1) { t1 = max(p, q); s1 = a } }
            if (n == 0) { best = t1; info?.let { it[0] = 0; it[1] = s1 * 2 + (if (d[s1] > 0) 1 else 0) } }
            else if (t0 <= t1 && t0 > 0 && t0 < best) { best = t0; info?.let { it[0] = n; it[1] = s0 } }
        }
        return best
    }

    private fun view(i: Int, n: Int): View {
        val a = i * 4 * PI / n; val yaw = -a - PI / 2 + .8 * sin(a * 3); val pitch = -.55 + .25 * sin(a * 5)
        val c = cos(yaw); val s = sin(yaw); val cp = cos(pitch); val sp = sin(pitch)
        return View.of(floatArrayOf(c.toFloat(), 0f, -s.toFloat(), 0f, (s * sp).toFloat(), cp.toFloat(), (c * sp).toFloat(), 0f, (s * cp).toFloat(), -sp.toFloat(), (c * cp).toFloat(), 0f,
            (1.3 * cos(a)).toFloat(), (1.35 + .2 * sin(2.7 * a)).toFloat(), (1.1 * sin(a)).toFloat(), 1f))
    }

    private fun distance(x: Float, y: Float, z: Float): Float {
        var best = Float.MAX_VALUE
        for ((n, b) in boxes.withIndex()) {
            val dx = max(b[0] - x, x - b[3]); val dy = max(b[1] - y, y - b[4]); val dz = max(b[2] - z, z - b[5])
            val m = max(dx, max(dy, dz))
            best = min(best, if (m <= 0) -m else if (n == 0) m else sqrt(max(dx, 0f).pow(2) + max(dy, 0f).pow(2) + max(dz, 0f).pow(2)))
        }
        return best
    }

    private fun stats(name: String, v: CloudView, fix: (Float, Float, Float) -> DoubleArray): Double {
        val e = ArrayList<Float>(); var plain = 0
        v.forEach(null) { _, x, y, z -> val p = fix(x, y, z); e += distance(p[0].toFloat(), p[1].toFloat(), p[2].toFloat()); if (abs(p[2] + 2) < .06 && p[1] > .3) plain++ }
        e.sort(); val rms = sqrt(e.sumOf { min(it, .2f).toDouble().pow(2) } / e.size)
        println("REFINE $name: ${e.size} points, median %.1f mm, 90 %% %.1f mm, rms %.1f mm, over 5 cm %.2f %%, plain wall $plain".format(e[e.size / 2] * 1000, e[e.size * 9 / 10] * 1000, rms * 1000, e.count { it > .05f } * 100.0 / e.size))
        return e[e.size / 2].toDouble()
    }

    @Test fun improvesDriftingScan() {
        OpenCV.loadLocally()
        val n = System.getenv("PHOTOS")?.toInt() ?: 80; val w = 960; val h = 720; val f = 700f
        val lens = Lens(1.008, .03, -.01) // the phone reports f slightly wrong and knows nothing of the distortion
        val set = PhotoSet(File(Files.createTempDirectory("r").toFile(), "photos"))
        val truth = List(n) { view(it, n) }
        val rnd = Random(4); var wobble = 0.0
        val tracked = truth.mapIndexed { i, v -> val s = i / (n - 1.0); wobble = wobble * .9 + .0015 * rnd.nextGaussian()
            val t = M3.exp(0.0, .045 * s + wobble, 0.0); View(M3.mul(v.r, M3.transposed(t)), M3.apply(t, v.c[0], v.c[1], v.c[2]).also { it[0] += .15 * s + wobble; it[1] -= .1 * s; it[2] += .07 * s }) }
        IntStream.range(0, n).parallel().forEach { i ->
            val v = truth[i]; val o = FloatArray(3) { v.c[it].toFloat() }; val px = ByteArray(w * h * 3); val r = Random(i.toLong()); val info = IntArray(2)
            val light = 1f + .15f * sin(i * .7f)
            for (y in 0 until h) for (x in 0 until w) {
                val u = (x + .5 - 480) / f; val q = (y + .5 - 360) / f; var a = u / lens.scale; var b = q / lens.scale
                repeat(4) { val t = a * a + b * b; val d = lens.scale * (1 + lens.k1 * t + lens.k2 * t * t); a = u / d; b = q / d }
                val dx = (v.r[0] * a + v.r[3] * b + v.r[6]).toFloat(); val dy = (v.r[1] * a + v.r[4] * b + v.r[7]).toFloat(); val dz = (v.r[2] * a + v.r[5] * b + v.r[8]).toFloat()
                val t = ray(o, dx, dy, dz, info); val p = floatArrayOf(o[0] + t * dx, o[1] + t * dy, o[2] + t * dz)
                val axis = if (info[0] == 0) info[1] / 2 else info[1]; val seed = info[0] * 7 + info[1]
                val s = p[(axis + 1) % 3]; val m = p[(axis + 2) % 3]
                val plain = info[0] == 0 && info[1] == 4 // the wall at z = -2
                val g = if (plain) .8f else .15f + .3f * noise(s * 6, m * 6, seed) + .25f * noise(s * 30, m * 30, seed) + .25f * noise(s * 110, m * 110, seed)
                for (c in 0..2) px[(y * w + x) * 3 + c] = ((g * light * (200 + 15 * ((seed + c) % 3))) + 2.5f * r.nextGaussian()).toInt().coerceIn(0, 255).toByte()
            }
            val m = Mat(h, w, CvType.CV_8UC3); m.put(0, 0, px); synchronized(set) { set.file(i) }; Imgcodecs.imwrite(set.file(i).path, m); m.release()
        }
        val before = Fusion(VoxelCloud(.01f)); val rgb = RgbFrame(1, 1, byteArrayOf(90, 90, 90))
        var bias = 0f
        for (i in 0 until n) {
            val v = truth[i]; val o = FloatArray(3) { v.c[it].toFloat() }; bias = bias * .9f + .006f * rnd.nextGaussian().toFloat()
            val d = ByteBuffer.allocateDirect(160 * 120 * 2).order(ByteOrder.LITTLE_ENDIAN); val k = ByteBuffer.allocateDirect(160 * 120)
            for (y in 0 until 120) for (x in 0 until 160) { val a = (x + .5 - 80) / 117; val b = (y + .5 - 60) / 117
                val z = ray(o, (v.r[0] * a + v.r[3] * b + v.r[6]).toFloat(), (v.r[1] * a + v.r[4] * b + v.r[7]).toFloat(), (v.r[2] * a + v.r[5] * b + v.r[8]).toFloat(), null)
                d.putShort((y * 160 + x) * 2, ((z + bias * z * z + .008f * z * z * rnd.nextGaussian().toFloat()) * 1000).toInt().toShort()); k.put(y * 160 + x, 220.toByte()) }
            val frame = DepthFrame(160, 120, Plane(d, 320, 2), Plane(k, 160, 1), 117f, 117f, 80f, 60f)
            val pose = tracked[i].toPose()
            before.integrate(i, frame, rgb, pose, 128, .2f, 4f)
            set.add(i, w, h, f, f, 480f, 360f, before.correct(pose), pose, i * 1000L)
            set.addDepth(PhotoSet.Depth.of(frame, rgb, pose, i * 1000L))
        }
        val t = System.nanoTime()
        val r = PhotoRefiner(set, .01f, 4f) { _, _ -> true }.run()
        println("REFINE %.1f s, ${r.photosUsed}/${r.photosTotal} photos, ${r.spots} spots, %.2f px, moved %.3f m, ${r.stereoPoints} stereo points, lens %.4f %.4f %.4f\nREFINE ${r.report}".format((System.nanoTime() - t) / 1e9, r.error, r.moved, r.lens.scale, r.lens.k1, r.lens.k2))
        // Where the scan starts is arbitrary: compare after the best common shift and turn about the vertical.
        fun aligned(v: List<View>): (Float, Float, Float) -> DoubleArray {
            val ca = DoubleArray(3) { k -> v.sumOf { it.c[k] } / n }; val cb = DoubleArray(3) { k -> truth.sumOf { it.c[k] } / n }
            var s = 0.0; var c = 0.0
            for (i in 0 until n) { val ax = v[i].c[0] - ca[0]; val az = v[i].c[2] - ca[2]; val bx = truth[i].c[0] - cb[0]; val bz = truth[i].c[2] - cb[2]; c += ax * bx + az * bz; s += az * bx - ax * bz }
            val turn = M3.exp(0.0, atan2(s, c), 0.0)
            return { x, y, z -> M3.apply(turn, x - ca[0], y - ca[1], z - ca[2]).also { for (k in 0..2) it[k] += cb[k] } }
        }
        fun poses(name: String, v: List<View>): Double { val fix = aligned(v); val e = sqrt((0 until n).sumOf { i -> val p = fix(v[i].c[0].toFloat(), v[i].c[1].toFloat(), v[i].c[2].toFloat()); (0..2).sumOf { (p[it] - truth[i].c[it]).pow(2) } } / n)
            fun len(q: List<View>) = (0 until n).sumOf { i -> sqrt((0..2).sumOf { (q[i].c[it] - q[(i + n / 4) % n].c[it]).pow(2) }) }
            println("REFINE poses $name: rms %.1f mm, scale %.4f".format(e * 1000, len(v) / len(truth))); return e }
        val aligned0 = set.photos().map { View.of(it.pose) }
        poses("tracked", tracked); val p0 = poses("aligned to depth", aligned0); val p1 = poses("photos", r.views)
        val s0 = stats("scan", before.cloud.view(), aligned(aligned0)); val s1 = stats("photos", r.cloud.view(), aligned(r.views))
        stats("scan smoothed", Smoother.smooth(before.cloud.view(), .1f).view(), aligned(aligned0)); stats("photos smoothed", Smoother.smooth(r.cloud.view(), .05f).view(), aligned(r.views))
        assertTrue(r.photosUsed >= n * .95) // some look at nothing but the plain wall
        assertEquals(1.008, r.lens.scale, .002); assertTrue(p1 < p0 * .4); assertTrue(s1 < s0 * .55)
    }
}
