package online.surveykit.scan.core

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.sqrt

/** Points summed up in coarse cells: weight, position and its products. That is enough to fit planes anywhere. */
internal class MomentGrid(val cell: Float) {
    var size = 0
        private set
    var keys = LongArray(1024)
        private set
    private var table = IntArray(4096)
    /** Per cell: w, x, y, z, xx, xy, xz, yy, yz, zz; positions are relative to the cell's corner. */
    var sums = DoubleArray(1024 * M)
        private set
    var count = IntArray(1024)
        private set
    /** The [now] at which each cell got its first point. */
    var born = IntArray(1024)
        private set
    var now = 0

    /** Returns the index of the point's cell. */
    fun add(x: Float, y: Float, z: Float, weight: Float): Int {
        val a = floor(x / cell).toInt(); val b = floor(y / cell).toInt(); val c = floor(z / cell).toInt()
        val k = findOrAdd(pack(a, b, c))
        count[k]++
        val w = weight.toDouble()
        val px = (x - a * cell).toDouble(); val py = (y - b * cell).toDouble(); val pz = (z - c * cell).toDouble()
        val s = k * M
        sums[s] += w; sums[s + 1] += w * px; sums[s + 2] += w * py; sums[s + 3] += w * pz
        sums[s + 4] += w * px * px; sums[s + 5] += w * px * py; sums[s + 6] += w * px * pz
        sums[s + 7] += w * py * py; sums[s + 8] += w * py * pz; sums[s + 9] += w * pz * pz
        return k
    }

    fun find(a: Int, b: Int, c: Int): Int {
        val key = pack(a, b, c)
        var s = slot(key)
        while (table[s] != 0) {
            if (keys[table[s] - 1] == key) return table[s] - 1
            s = (s + 1) and (table.size - 1)
        }
        return -1
    }

    private fun findOrAdd(key: Long): Int {
        var s = slot(key)
        while (table[s] != 0) {
            if (keys[table[s] - 1] == key) return table[s] - 1
            s = (s + 1) and (table.size - 1)
        }
        if (size == keys.size) {
            val n = size * 2
            keys = keys.copyOf(n); sums = sums.copyOf(n * M); count = count.copyOf(n); born = born.copyOf(n)
            table = IntArray(n * 4)
            for (i in 0 until size) table[free(keys[i])] = i + 1
            s = free(key)
        }
        keys[size] = key
        born[size] = now
        table[s] = ++size
        return size - 1
    }

    private fun free(key: Long): Int {
        var s = slot(key)
        while (table[s] != 0) s = (s + 1) and (table.size - 1)
        return s
    }

    private fun slot(key: Long) = ((key * -0x61c8864680b583ebL) ushr 32).toInt() and (table.size - 1)
    private fun pack(a: Int, b: Int, c: Int) =
        ((a + BIAS).toLong() shl 42) or ((b + BIAS).toLong() shl 21) or (c + BIAS).toLong()

    inline fun neighbours(k: Int, f: (Int) -> Unit) {
        val a = (keys[k] ushr 42).toInt() - BIAS
        val b = (keys[k] ushr 21 and MASK).toInt() - BIAS
        val c = (keys[k] and MASK).toInt() - BIAS
        for (da in -1..1) for (db in -1..1) for (dc in -1..1) {
            val n = find(a + da, b + db, c + dc)
            if (n >= 0) f(n)
        }
    }

    companion object {
        const val M = 10
        const val BIAS = 1 shl 20
        const val MASK = (1L shl 21) - 1
    }
}

/** Weighted plane fit around one point. Holds scratch memory, so use one per thread. */
/** Uses only cells born up to [newest]. */
internal class PlaneFit(private val grid: MomentGrid, var newest: Int = Int.MAX_VALUE) {
    private val cell = grid.cell
    private val m = DoubleArray(MomentGrid.M)
    private val direction = DoubleArray(3)

    /** Results of [at]: unit normal, and the signed way along it from the point to the plane. */
    val normal = FloatArray(3)
    var distance = 0f
        private set
    /** How much the surroundings bend: 0 = plane, about 0.08 = right-angled corner, 1 = nothing there. */
    var bend = 1f
        private set

    fun at(x: Float, y: Float, z: Float) {
        m.fill(0.0)
        val a = floor(x / cell).toInt(); val b = floor(y / cell).toInt(); val c = floor(z / cell).toInt()
        for (da in -1..1) for (db in -1..1) for (dc in -1..1) {
            val k = grid.find(a + da, b + db, c + dc)
            if (k < 0 || grid.born[k] > newest) continue
            val g = grid.sums
            val s = k * MomentGrid.M
            // Shift of the cell's corner relative to the point.
            val ox = ((a + da) * cell - x).toDouble(); val oy = ((b + db) * cell - y).toDouble(); val oz = ((c + dc) * cell - z).toDouble()
            val w = g[s]
            val cx = g[s + 1] / w + ox; val cy = g[s + 2] / w + oy; val cz = g[s + 3] / w + oz
            val f = exp(-(cx * cx + cy * cy + cz * cz) / (2 * 0.36 * cell * cell))
            m[0] += f * w
            m[1] += f * w * cx; m[2] += f * w * cy; m[3] += f * w * cz
            m[4] += f * (g[s + 4] + 2 * ox * g[s + 1] + w * ox * ox)
            m[5] += f * (g[s + 5] + ox * g[s + 2] + oy * g[s + 1] + w * ox * oy)
            m[6] += f * (g[s + 6] + ox * g[s + 3] + oz * g[s + 1] + w * ox * oz)
            m[7] += f * (g[s + 7] + 2 * oy * g[s + 2] + w * oy * oy)
            m[8] += f * (g[s + 8] + oy * g[s + 3] + oz * g[s + 2] + w * oy * oz)
            m[9] += f * (g[s + 9] + 2 * oz * g[s + 3] + w * oz * oz)
        }
        val w = m[0]
        if (w <= 0) { bend = 1f; distance = 0f; return }
        val mx = m[1] / w; val my = m[2] / w; val mz = m[3] / w
        bend = smallestDirection(
            m[4] / w - mx * mx, m[5] / w - mx * my, m[6] / w - mx * mz,
            m[7] / w - my * my, m[8] / w - my * mz, m[9] / w - mz * mz,
        ).toFloat()
        for (i in 0..2) normal[i] = direction[i].toFloat()
        distance = (mx * direction[0] + my * direction[1] + mz * direction[2]).toFloat()
    }

    /** Puts the direction of least spread into [direction] and returns its share of the whole spread. */
    private fun smallestDirection(xx: Double, xy: Double, xz: Double, yy: Double, yz: Double, zz: Double): Double {
        val q = (xx + yy + zz) / 3
        if (q <= 1e-12) return 1.0
        val p = sqrt(((xx - q) * (xx - q) + (yy - q) * (yy - q) + (zz - q) * (zz - q) + 2 * (xy * xy + xz * xz + yz * yz)) / 6)
        if (p < 1e-9) return 1.0
        val a = (xx - q) / p; val d = (yy - q) / p; val f = (zz - q) / p
        val b = xy / p; val c = xz / p; val e = yz / p
        val r = ((a * (d * f - e * e) - b * (b * f - e * c) + c * (b * e - d * c)) / 2).coerceIn(-1.0, 1.0)
        val l = q + 2 * p * cos(acos(r) / 3 + 2 * PI / 3)
        // The normal is perpendicular to the rows of (A - l I); the longest cross product is the safest.
        val m0 = xx - l; val m1 = yy - l; val m2 = zz - l
        var best = 0.0
        fun candidate(x: Double, y: Double, z: Double) {
            val n = x * x + y * y + z * z
            if (n > best) { best = n; direction[0] = x; direction[1] = y; direction[2] = z }
        }
        candidate(xy * yz - xz * m1, xz * xy - m0 * yz, m0 * m1 - xy * xy)
        candidate(xy * m2 - xz * yz, xz * xz - m0 * m2, m0 * yz - xy * xz)
        candidate(m1 * m2 - yz * yz, yz * xz - xy * m2, xy * yz - m1 * xz)
        if (best <= 0.0) return 1.0
        val n = sqrt(best)
        for (i in 0..2) direction[i] /= n
        return abs(l) / (3 * q)
    }
}
