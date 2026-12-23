package online.surveykit.scan.core

import java.util.stream.IntStream
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** Position and orientation of a photo. Camera axes: x right, y down, z forward. */
internal class View(
    /** Row-major rotation from cloud to camera. */
    val r: DoubleArray,
    /** Where the camera stands. */
    val c: DoubleArray,
) {
    fun copy() = View(r.copyOf(), c.copyOf())

    /** Column-major camera-to-cloud matrix with y up and the camera looking along -z. */
    fun toPose() = floatArrayOf(
        r[0].toFloat(), r[1].toFloat(), r[2].toFloat(), 0f, -r[3].toFloat(), -r[4].toFloat(), -r[5].toFloat(), 0f,
        -r[6].toFloat(), -r[7].toFloat(), -r[8].toFloat(), 0f, c[0].toFloat(), c[1].toFloat(), c[2].toFloat(), 1f)

    companion object {
        fun of(p: FloatArray) = View(
            doubleArrayOf(p[0].toDouble(), p[1].toDouble(), p[2].toDouble(), -p[4].toDouble(), -p[5].toDouble(), -p[6].toDouble(), -p[8].toDouble(), -p[9].toDouble(), -p[10].toDouble()),
            doubleArrayOf(p[12].toDouble(), p[13].toDouble(), p[14].toDouble()))
    }
}

/** 3 x 3 matrices, row-major. */
internal object M3 {
    fun mul(a: DoubleArray, b: DoubleArray) = DoubleArray(9) { a[it / 3 * 3] * b[it % 3] + a[it / 3 * 3 + 1] * b[it % 3 + 3] + a[it / 3 * 3 + 2] * b[it % 3 + 6] }
    fun transposed(a: DoubleArray) = DoubleArray(9) { a[it % 3 * 3 + it / 3] }
    fun apply(a: DoubleArray, x: Double, y: Double, z: Double) = DoubleArray(3) { a[it * 3] * x + a[it * 3 + 1] * y + a[it * 3 + 2] * z }

    fun exp(x: Double, y: Double, z: Double): DoubleArray {
        val t = sqrt(x * x + y * y + z * z)
        val a = if (t < 1e-9) 1.0 else sin(t) / t
        val b = if (t < 1e-9) 0.5 else (1 - cos(t)) / (t * t)
        return doubleArrayOf(
            1 - b * (y * y + z * z), b * x * y - a * z, b * x * z + a * y,
            b * x * y + a * z, 1 - b * (x * x + z * z), b * y * z - a * x,
            b * x * z - a * y, b * y * z + a * x, 1 - b * (x * x + y * y))
    }

    fun log(r: DoubleArray): DoubleArray {
        val t = acos(((r[0] + r[4] + r[8] - 1) / 2).coerceIn(-1.0, 1.0))
        val k = if (t < 1e-7) 0.5 else t / (2 * sin(t))
        return doubleArrayOf(k * (r[7] - r[5]), k * (r[2] - r[6]), k * (r[3] - r[1]))
    }
}

/** Shared by all photos: the focal length is off by a common factor and the lens distorts radially. */
internal class Lens(var scale: Double = 1.0, var k1: Double = 0.0, var k2: Double = 0.0)

/**
 * Finds the camera poses, point positions and lens parameters that agree best with where the points appear in
 * the photos. The phone's own tracking takes part as well: it is accurate over short distances, which gives the scale,
 * and it knows which way is down.
 */
internal class BundleAdjuster(
    val views: List<View>,
    /** fx, fy, cx, cy per photo. */
    private val intrinsics: List<DoubleArray>,
    /** The poses as tracked, only used from one photo to the next. */
    private val tracked: List<View>,
    val lens: Lens = Lens(),
) {
    /** x, y, z per point. */
    var points = DoubleArray(0)
    /** Observations of point p are start[p] until start[p + 1]. */
    var start = IntArray(1)
    var obsView = IntArray(0)
    var obsXy = FloatArray(0)
    var used = BooleanArray(0)

    private val initial = views.map { it.copy() }
    private val n = views.size * 6 + 3
    private val threads = minOf(4, Runtime.getRuntime().availableProcessors())

    /** Reprojection error in pixels, or a huge value behind the camera. */
    fun error(p: Int, o: Int): Double {
        val v = views[obsView[o]]
        val k = intrinsics[obsView[o]]
        val x = M3.apply(v.r, points[p * 3] - v.c[0], points[p * 3 + 1] - v.c[1], points[p * 3 + 2] - v.c[2])
        if (x[2] < 0.05) return 1e6
        val a = x[0] / x[2]; val b = x[1] / x[2]; val q = a * a + b * b
        val d = lens.scale * (1 + lens.k1 * q + lens.k2 * q * q)
        val du = k[0] * d * a + k[2] - obsXy[o * 2]; val dv = k[1] * d * b + k[3] - obsXy[o * 2 + 1]
        return sqrt(du * du + dv * dv)
    }

    /** [soft] is the error in pixels from which an observation loses influence. */
    fun run(iterations: Int, soft: Double, alive: () -> Boolean = { true }) {
        var lambda = 1e-4
        var cost = cost(soft)
        repeat(iterations) {
            if (!alive()) return
            val sys = build(soft)
            var better = false
            for (attempt in 0 until 5) {
                val viewsBefore = views.map { it.copy() }
                val pointsBefore = points.copyOf()
                val lensBefore = doubleArrayOf(lens.scale, lens.k1, lens.k2)
                if (sys.solve(lambda)) {
                    val now = cost(soft)
                    if (now < cost) {
                        val gain = (cost - now) / cost
                        cost = now
                        lambda = maxOf(1e-9, lambda / 5)
                        if (gain < 1e-5) return
                        better = true
                        break
                    }
                }
                for ((i, v) in viewsBefore.withIndex()) { v.r.copyInto(views[i].r); v.c.copyInto(views[i].c) }
                points = pointsBefore
                lens.scale = lensBefore[0]; lens.k1 = lensBefore[1]; lens.k2 = lensBefore[2]
                lambda *= 8
            }
            if (!better) return
        }
    }

    private fun cost(soft: Double): Double {
        val sum = IntStream.range(0, start.size - 1).parallel().mapToDouble { p ->
            var s = 0.0
            for (o in start[p] until start[p + 1]) if (used[o]) { val e = minOf(error(p, o), 1e4); s += if (e < soft) e * e else 2 * soft * e - soft * soft }
            s
        }.sum()
        return sum + priors().sumOf { p -> p.value().sumOf { it * it } }
    }

    /** What is known besides the photos. Residuals are in units of their standard deviation. */
    private class Prior(val views: IntArray, val value: () -> DoubleArray)

    private fun priors(): List<Prior> {
        val out = ArrayList<Prior>()
        for (i in views.indices) {
            val v = views[i]; val v0 = initial[i]
            out += Prior(intArrayOf(i)) {
                // Tilt is known well from gravity; the position only roughly.
                DoubleArray(6) { if (it < 3) (v.r[it * 3 + 1] - v0.r[it * 3 + 1]) / 0.006 else (v.c[it - 3] - v0.c[it - 3]) / 0.15 }
            }
            if (i == 0) continue
            val a = views[i - 1]
            val t = relative(tracked[i - 1], tracked[i])
            val turn = M3.mul(tracked[i].r, M3.transposed(tracked[i - 1].r))
            val length = sqrt(t.sumOf { it * it })
            if (length > 1.0) continue // the scan was interrupted here
            out += Prior(intArrayOf(i - 1, i)) {
                val s = relative(a, v)
                val w = M3.log(M3.mul(M3.mul(v.r, M3.transposed(a.r)), M3.transposed(turn)))
                DoubleArray(6) { if (it < 3) (s[it] - t[it]) / (0.003 + 0.02 * length) else w[it - 3] / 0.004 }
            }
        }
        return out
    }

    private fun relative(a: View, b: View) = M3.apply(a.r, b.c[0] - a.c[0], b.c[1] - a.c[1], b.c[2] - a.c[2])

    private fun move(v: View, k: Int, d: Double) {
        if (k < 3) M3.mul(M3.exp(if (k == 0) d else 0.0, if (k == 1) d else 0.0, if (k == 2) d else 0.0), v.r).copyInto(v.r) else v.c[k - 3] += d
    }

    /** Normal equations. Camera unknowns: 3 turn, 3 position each; the last three are the lens. */
    private inner class Normal(val h: Array<DoubleArray>, val g: DoubleArray, val v: DoubleArray, val gp: DoubleArray, val w: DoubleArray, val wl: DoubleArray)

    private inner class System(val full: Normal) {
        fun solve(lambda: Double): Boolean {
            val parts = arrayOfNulls<Array<DoubleArray>>(threads)
            val rhs = Array(threads) { DoubleArray(n) }
            val m = start.size - 1
            val inverse = DoubleArray(m * 9)
            IntStream.range(0, threads).parallel().forEach { t ->
                val s = Array(n) { DoubleArray(it + 1) }
                val b = rhs[t]
                val y = DoubleArray(18)
                for (p in m * t / threads until (m * (t + 1L) / threads).toInt()) {
                    if (!invert(full.v, p, lambda, inverse)) continue
                    // The lens acts like one more camera which sees every point.
                    val from = start[p]; val to = start[p + 1]
                    for (i in from..to) {
                        if (i < to && !used[i]) continue
                        val di = if (i < to) 6 else 3
                        val wi = if (i < to) full.w else full.wl
                        val oi = if (i < to) i * 18 else p * 9
                        val ri = if (i < to) obsView[i] * 6 else n - 3
                        for (r in 0 until di) for (c in 0..2) y[r * 3 + c] = wi[oi + r * 3] * inverse[p * 9 + c] + wi[oi + r * 3 + 1] * inverse[p * 9 + 3 + c] + wi[oi + r * 3 + 2] * inverse[p * 9 + 6 + c]
                        for (r in 0 until di) b[ri + r] -= y[r * 3] * full.gp[p * 3] + y[r * 3 + 1] * full.gp[p * 3 + 1] + y[r * 3 + 2] * full.gp[p * 3 + 2]
                        for (j in from..to) {
                            if (j < to && !used[j]) continue
                            val rj = if (j < to) obsView[j] * 6 else n - 3
                            if (rj > ri) continue
                            val dj = if (j < to) 6 else 3
                            val wj = if (j < to) full.w else full.wl
                            val oj = if (j < to) j * 18 else p * 9
                            for (r in 0 until di) {
                                val row = s[ri + r]
                                for (c in 0 until if (rj == ri) minOf(dj, r + 1) else dj) row[rj + c] -= y[r * 3] * wj[oj + c * 3] + y[r * 3 + 1] * wj[oj + c * 3 + 1] + y[r * 3 + 2] * wj[oj + c * 3 + 2]
                            }
                        }
                    }
                }
                parts[t] = s
            }
            val s = parts[0]!!
            val x = DoubleArray(n)
            IntStream.range(0, n).parallel().forEach { i ->
                for (t in 1 until threads) { val q = parts[t]!![i]; for (k in 0..i) s[i][k] += q[k] }
                for (k in 0..i) s[i][k] += full.h[i][k]
                s[i][i] += lambda * full.h[i][i] + 1e-9
                x[i] = full.g[i]
                for (t in 0 until threads) x[i] += rhs[t][i]
            }
            if (!cholesky(s, x)) return false

            for (i in views.indices) {
                val v = views[i]
                M3.mul(M3.exp(x[i * 6], x[i * 6 + 1], x[i * 6 + 2]), v.r).copyInto(v.r)
                for (a in 0..2) v.c[a] += x[i * 6 + 3 + a]
            }
            lens.scale += x[n - 3]; lens.k1 += x[n - 2]; lens.k2 += x[n - 1]
            val moved = points.copyOf()
            for (p in 0 until m) {
                val e = DoubleArray(3) { full.gp[p * 3 + it] }
                for (o in start[p] until start[p + 1]) if (used[o]) for (c in 0..2) for (r in 0..5) e[c] -= full.w[o * 18 + r * 3 + c] * x[obsView[o] * 6 + r]
                for (c in 0..2) for (r in 0..2) e[c] -= full.wl[p * 9 + r * 3 + c] * x[n - 3 + r]
                for (r in 0..2) moved[p * 3 + r] += inverse[p * 9 + r * 3] * e[0] + inverse[p * 9 + r * 3 + 1] * e[1] + inverse[p * 9 + r * 3 + 2] * e[2]
            }
            points = moved
            return true
        }
    }

    private fun build(soft: Double): System {
        val m = start.size - 1
        val v = DoubleArray(m * 9); val gp = DoubleArray(m * 3); val wl = DoubleArray(m * 9); val w = DoubleArray(obsView.size * 18)
        val h = Array(n) { DoubleArray(it + 1) }
        val g = DoubleArray(n)
        // Camera blocks are gathered per thread and then added up.
        val hc = Array(threads) { DoubleArray(views.size * 36) }; val hl = Array(threads) { DoubleArray(views.size * 18) }
        val ll = Array(threads) { DoubleArray(9) }; val gs = Array(threads) { DoubleArray(n) }
        IntStream.range(0, threads).parallel().forEach { t ->
            val ju = DoubleArray(12); val jv = DoubleArray(12) // turn, position, lens, point
            for (p in m * t / threads until (m * (t + 1L) / threads).toInt()) for (o in start[p] until start[p + 1]) {
                if (!used[o]) continue
                val i = obsView[o]
                val c = views[i]; val k = intrinsics[i]; val r = c.r
                val x = M3.apply(r, points[p * 3] - c.c[0], points[p * 3 + 1] - c.c[1], points[p * 3 + 2] - c.c[2])
                if (x[2] < 0.05) continue
                val iz = 1 / x[2]
                val a = x[0] * iz; val b = x[1] * iz; val q = a * a + b * b
                val d = 1 + lens.k1 * q + lens.k2 * q * q
                val e = 2 * lens.k1 + 4 * lens.k2 * q
                val fu = k[0] * lens.scale; val fv = k[1] * lens.scale
                // How the pixel moves with the normalized coordinates, then with the point in the camera.
                val uu = fu * (d + a * a * e); val uv = fu * a * b * e; val vu = fv * a * b * e; val vv = fv * (d + b * b * e)
                val ux = uu * iz; val uy = uv * iz; val uz = -(uu * a + uv * b) * iz
                val vx = vu * iz; val vy = vv * iz; val vz = -(vu * a + vv * b) * iz
                fun fill(j: DoubleArray, jx: Double, jy: Double, jz: Double) {
                    j[0] = jz * x[1] - jy * x[2]; j[1] = jx * x[2] - jz * x[0]; j[2] = jy * x[0] - jx * x[1]
                    for (s in 0..2) { j[9 + s] = jx * r[s] + jy * r[3 + s] + jz * r[6 + s]; j[3 + s] = -j[9 + s] }
                }
                fill(ju, ux, uy, uz); fill(jv, vx, vy, vz)
                ju[6] = k[0] * d * a; jv[6] = k[1] * d * b
                ju[7] = fu * a * q; jv[7] = fv * b * q
                ju[8] = ju[7] * q; jv[8] = jv[7] * q
                val eu = obsXy[o * 2] - (fu * d * a + k[2]); val ev = obsXy[o * 2 + 1] - (fv * d * b + k[3])
                val size = sqrt(eu * eu + ev * ev)
                val weight = if (size < soft) 1.0 else soft / size
                for (s in 0..5) {
                    for (u in 0..5) hc[t][i * 36 + s * 6 + u] += weight * (ju[s] * ju[u] + jv[s] * jv[u])
                    for (u in 0..2) { hl[t][i * 18 + u * 6 + s] += weight * (ju[s] * ju[6 + u] + jv[s] * jv[6 + u]); w[o * 18 + s * 3 + u] = weight * (ju[s] * ju[9 + u] + jv[s] * jv[9 + u]) }
                    gs[t][i * 6 + s] += weight * (ju[s] * eu + jv[s] * ev)
                }
                for (s in 0..2) {
                    for (u in 0..2) {
                        ll[t][s * 3 + u] += weight * (ju[6 + s] * ju[6 + u] + jv[6 + s] * jv[6 + u])
                        wl[p * 9 + s * 3 + u] += weight * (ju[6 + s] * ju[9 + u] + jv[6 + s] * jv[9 + u])
                        v[p * 9 + s * 3 + u] += weight * (ju[9 + s] * ju[9 + u] + jv[9 + s] * jv[9 + u])
                    }
                    gs[t][n - 3 + s] += weight * (ju[6 + s] * eu + jv[6 + s] * ev)
                    gp[p * 3 + s] += weight * (ju[9 + s] * eu + jv[9 + s] * ev)
                }
            }
        }
        for (t in 0 until threads) {
            for (i in views.indices) {
                for (s in 0..5) for (u in 0..s) h[i * 6 + s][i * 6 + u] += hc[t][i * 36 + s * 6 + u]
                for (u in 0..2) for (s in 0..5) h[n - 3 + u][i * 6 + s] += hl[t][i * 18 + u * 6 + s]
            }
            for (s in 0..2) for (u in 0..s) h[n - 3 + s][n - 3 + u] += ll[t][s * 3 + u]
            for (i in 0 until n) g[i] += gs[t][i]
        }
        // The lens is roughly known.
        val known = doubleArrayOf(lens.scale - 1, lens.k1, lens.k2); val sigma = doubleArrayOf(0.02, 0.1, 0.1)
        for (s in 0..2) { val q = 1 / (sigma[s] * sigma[s]); h[n - 3 + s][n - 3 + s] += q; g[n - 3 + s] -= q * known[s] }
        for (prior in priors()) {
            val at = prior.value()
            val step = 1e-6
            val j = Array(prior.views.size * 6) { c ->
                val view = views[prior.views[c / 6]]
                val r = view.r.copyOf(); val before = view.c.copyOf()
                move(view, c % 6, step)
                val there = prior.value()
                r.copyInto(view.r); before.copyInto(view.c)
                DoubleArray(6) { (there[it] - at[it]) / step }
            }
            for (a in j.indices) {
                val ra = prior.views[a / 6] * 6 + a % 6
                for (b in 0..a) { val rb = prior.views[b / 6] * 6 + b % 6; h[ra][rb] += (0..5).sumOf { j[a][it] * j[b][it] } }
                g[ra] -= (0..5).sumOf { j[a][it] * at[it] }
            }
        }
        return System(Normal(h, g, v, gp, w, wl))
    }

    private fun invert(v: DoubleArray, p: Int, lambda: Double, out: DoubleArray): Boolean {
        val o = p * 9
        val a = v[o] * (1 + lambda) + 1e-6; val b = v[o + 1]; val c = v[o + 2]
        val d = v[o + 4] * (1 + lambda) + 1e-6; val e = v[o + 5]; val f = v[o + 8] * (1 + lambda) + 1e-6
        val x = d * f - e * e; val y = c * e - b * f; val z = b * e - c * d
        val det = a * x + b * y + c * z
        if (abs(det) < 1e-15) return false
        out[o] = x / det; out[o + 1] = y / det; out[o + 2] = z / det
        out[o + 3] = out[o + 1]; out[o + 4] = (a * f - c * c) / det; out[o + 5] = (b * c - a * e) / det
        out[o + 6] = out[o + 2]; out[o + 7] = out[o + 5]; out[o + 8] = (a * d - b * b) / det
        return true
    }

    /** Solves s x = b in place; [s] is a lower triangle. */
    private fun cholesky(s: Array<DoubleArray>, x: DoubleArray): Boolean {
        for (k in 0 until n step BLOCK) {
            val end = minOf(n, k + BLOCK)
            for (i in k until end) for (j in k..i) {
                var q = s[i][j]
                for (c in k until j) q -= s[i][c] * s[j][c]
                if (i != j) s[i][j] = q / s[j][j] else { if (!(q > 0)) return false; s[i][i] = sqrt(q) }
            }
            IntStream.range(end, n).parallel().forEach { i ->
                val row = s[i]
                for (j in k until end) { var q = row[j]; val o = s[j]; for (c in k until j) q -= row[c] * o[c]; row[j] = q / o[j] }
            }
            IntStream.range(end, n).parallel().forEach { i ->
                val row = s[i]
                for (j in end..i) { val o = s[j]; var q = 0.0; for (c in k until end) q += row[c] * o[c]; row[j] -= q }
            }
        }
        for (i in 0 until n) { var q = x[i]; for (j in 0 until i) q -= s[i][j] * x[j]; x[i] = q / s[i][i] }
        for (i in n - 1 downTo 0) { x[i] /= s[i][i]; for (j in 0 until i) x[j] -= s[i][j] * x[i] }
        return true
    }

    private companion object { const val BLOCK = 48 }
}
