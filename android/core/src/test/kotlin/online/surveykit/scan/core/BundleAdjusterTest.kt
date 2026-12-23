package online.surveykit.scan.core

import org.junit.Assert.*
import org.junit.Test
import java.util.Random
import kotlin.math.*

class BundleAdjusterTest {
    private fun apart(w: List<View>, i: Int, j: Int): Double = sqrt((0..2).sumOf { (w[i].c[it] - w[j].c[it]).pow(2) })

    @Test fun recoversPosesAndLens() {
        val rnd = Random(3)
        val k = doubleArrayOf(720.0, 720.0, 480.0, 360.0)
        fun view(i: Int): View { val a = i * 2 * PI / 60; val y = a + PI
            // Standing on a circle, looking across it.
            return View(M3.mul(M3.exp(.15 * sin(a * 3), 0.0, 0.0), doubleArrayOf(cos(y), 0.0, -sin(y), 0.0, -1.0, 0.0, -sin(y), 0.0, -cos(y))), doubleArrayOf(1.2 * sin(a), 1.4 + .2 * sin(2 * a), 1.2 * cos(a))) }
        val truth = List(60, ::view)
        // Tracking drifts by 12 cm and 1.5 degrees in total.
        val tracked = truth.mapIndexed { i, v -> val s = i / 59.0
            View(M3.mul(v.r, M3.exp(0.0, -.026 * s, 0.0)), M3.apply(M3.exp(0.0, .026 * s, 0.0), v.c[0], v.c[1], v.c[2]).also { it[0] += .1 * s; it[1] -= .06 * s }) }
        val lens = Lens(1.01, .04, -.01)
        val pts = ArrayList<Double>(); val start = arrayListOf(0); val ov = ArrayList<Int>(); val xy = ArrayList<Float>()
        while (start.size < 4000) {
            val a = rnd.nextDouble() * 2 * PI; val r = 2 + rnd.nextDouble(); val p = doubleArrayOf(r * sin(a), 2.5 * rnd.nextDouble(), r * cos(a)); val before = ov.size
            for ((i, v) in truth.withIndex()) {
                val c = M3.apply(v.r, p[0] - v.c[0], p[1] - v.c[1], p[2] - v.c[2]); if (c[2] < .3) continue
                val x = c[0] / c[2]; val y = c[1] / c[2]; val q = x * x + y * y; val d = lens.scale * (1 + lens.k1 * q + lens.k2 * q * q)
                val u = 720 * d * x + 480; val w = 720 * d * y + 360
                if (q < 1 && u in 0.0..960.0 && w in 0.0..720.0) { ov += i; val bad = if (rnd.nextInt(50) == 0) 60 else 0; xy += (u + .4 * rnd.nextGaussian() + bad).toFloat(); xy += (w + .4 * rnd.nextGaussian()).toFloat() }
            }
            if (ov.size - before < 2) { while (ov.size > before) { ov.removeLast(); xy.removeLast(); xy.removeLast() }; continue }
            for (c in p) pts.add(c + .05 * rnd.nextGaussian())
            start += ov.size
        }
        val ba = BundleAdjuster(tracked.map { it.copy() }, List(60) { k }, tracked)
        ba.points = pts.toDoubleArray(); ba.start = start.toIntArray(); ba.obsView = ov.toIntArray(); ba.obsXy = xy.toFloatArray(); ba.used = BooleanArray(ov.size) { true }
        val t = System.nanoTime(); ba.run(15, 10.0); ba.run(15, 1.0); val ms = (System.nanoTime() - t) / 1000000
        fun gap(v: List<View>) = sqrt((0 until 60).sumOf { i -> // distance between opposite photos, free of the choice of origin
            val j = (i + 25) % 60; (apart(v, i, j) - apart(truth, i, j)).pow(2) } / 60)
        println("BA ${ov.size} obs, $ms ms, gaps %.1f -> %.2f mm, lens %.4f %.4f %.4f".format(gap(tracked) * 1000, gap(ba.views) * 1000, ba.lens.scale, ba.lens.k1, ba.lens.k2))
        assertTrue(gap(ba.views) < gap(tracked) * .15); assertEquals(1.01, ba.lens.scale, .002); assertEquals(.04, ba.lens.k1, .01)
    }
}
