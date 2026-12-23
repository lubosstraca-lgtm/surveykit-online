package online.surveykit.scan.core

import kotlin.math.abs
import kotlin.math.hypot

/** A plan polygon ([xs], [zs]) with a height range, in cloud coordinates (Y up). */
class Region(val xs: FloatArray, val zs: FloatArray, val yMin: Float, val yMax: Float) {
    init { require(xs.size == zs.size && xs.size >= 3) }

    val minX = xs.min(); val maxX = xs.max()
    val minZ = zs.min(); val maxZ = zs.max()

    fun contains(x: Float, y: Float, z: Float) = y in yMin..yMax && containsPlan(x, z)

    fun containsPlan(x: Float, z: Float): Boolean {
        if (x < minX || x > maxX || z < minZ || z > maxZ) return false
        var inside = false
        var j = xs.size - 1
        for (i in xs.indices) {
            if ((zs[i] > z) != (zs[j] > z) && x < (xs[j] - xs[i]) * (z - zs[i]) / (zs[j] - zs[i]) + xs[i]) inside = !inside
            j = i
        }
        return inside
    }

    val area: Float
        get() {
            var sum = 0.0
            var j = xs.size - 1
            for (i in xs.indices) { sum += (xs[j] - xs[0]).toDouble() * (zs[i] - zs[0]) - (xs[i] - xs[0]).toDouble() * (zs[j] - zs[0]); j = i }
            return (abs(sum) / 2).toFloat()
        }

    fun distanceToEdge(x: Float, z: Float): Float {
        var best = Float.MAX_VALUE
        var j = xs.size - 1
        for (i in xs.indices) {
            val dx = xs[i] - xs[j]; val dz = zs[i] - zs[j]
            val len = dx * dx + dz * dz
            val t = if (len == 0f) 0f else (((x - xs[j]) * dx + (z - zs[j]) * dz) / len).coerceIn(0f, 1f)
            best = minOf(best, hypot(x - xs[j] - t * dx, z - zs[j] - t * dz))
            j = i
        }
        return best
    }

    /** False when the outline crosses itself, which would make the area and volume meaningless. */
    val isSimple: Boolean
        get() {
            val n = xs.size
            fun side(a: Int, b: Int, c: Int) = (xs[b] - xs[a]) * (zs[c] - zs[a]) - (zs[b] - zs[a]) * (xs[c] - xs[a]) > 0
            for (i in 0 until n) for (j in i + 2 until n) {
                val i2 = i + 1; val j2 = (j + 1) % n
                if (j2 != i && side(i, i2, j) != side(i, i2, j2) && side(j, j2, i) != side(j, j2, i2)) return false
            }
            return true
        }
}
