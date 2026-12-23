package online.surveykit.scan.core

import kotlin.math.abs
import kotlin.math.exp

/** Counts points by height to recognise the floor. */
internal class HeightLevels {
    private val counts = FloatArray(LEVELS)

    fun add(y: Float) {
        val level = (y / LEVEL + LEVELS / 2).toInt()
        if (level in 0 until LEVELS) counts[level] += 1f
    }

    /** The lowest distinct level under [highest], with next to nothing below it, or null. */
    fun floor(highest: Float = Float.MAX_VALUE): Float? {
        // Ten centimetres wide, because phone depth makes a floor that thick.
        fun window(i: Int): Float { var s = 0f; for (k in -2..2) s += counts[i + k]; return s }
        val total = counts.sum()
        var below = 0f
        for (i in 15 until LEVELS - 15) {
            below += counts[i - 10]
            if (below > total * 0.04f || (i - LEVELS / 2) * LEVEL > highest) return null
            val n = window(i)
            // Walls fill all levels evenly, a floor stands out.
            if (n == 0f || n < total * 0.03f || n < window(i + 1) || n < window(i - 1) || n < 2 * window(i + 12)) continue
            var s = 0f
            for (k in -2..2) s += counts[i + k] * (i + k + 0.5f)
            return (s / n - LEVELS / 2) * LEVEL
        }
        return null
    }

    private companion object {
        const val LEVEL = 0.02f
        const val LEVELS = 1000 // 10 m up and down
    }
}

/**
 * Makes the floor of a finished indoor scan level. Its height is measured over a coarse grid and the smooth
 * difference from one level is taken out. The effect fades out upwards, so furniture tops and walls stay as measured.
 */
object FloorLeveler {
    /** Null if no floor was recognised. */
    fun level(c: CloudView): VoxelCloud? {
        val levels = HeightLevels()
        var x0 = Float.MAX_VALUE; var x1 = -Float.MAX_VALUE; var z0 = Float.MAX_VALUE; var z1 = -Float.MAX_VALUE
        c.forEach(null) { _, x, y, z ->
            levels.add(y)
            x0 = minOf(x0, x); x1 = maxOf(x1, x); z0 = minOf(z0, z); z1 = maxOf(z1, z)
        }
        val rough = levels.floor() ?: return null
        val w = ((x1 - x0) / CELL).toInt() + 1
        val h = ((z1 - z0) / CELL).toInt() + 1

        // The most common height in each cell. Unlike a mean it is not pulled up by furniture standing there.
        val bins = Array(w * h) { IntArray(BINS) }
        c.forEach(null) { _, x, y, z ->
            val b = ((y - rough + REACH) / (2 * REACH) * BINS).toInt()
            if (y > rough - REACH && b in 0 until BINS) bins[((z - z0) / CELL).toInt() * w + ((x - x0) / CELL).toInt()][b]++
        }
        val need = (CELL / c.voxelSize).let { it * it } * 0.25f
        val height = FloatArray(w * h) { k ->
            val b = bins[k]
            var best = 1
            for (i in 1 until BINS - 1) if (b[i - 1] + b[i] + b[i + 1] > b[best - 1] + b[best] + b[best + 1]) best = i
            val n = b[best - 1] + b[best] + b[best + 1]
            if (n < need) Float.NaN else ((b[best - 1] * (best - 0.5f) + b[best] * (best + 0.5f) + b[best + 1] * (best + 1.5f)) / n / BINS * 2 - 1) * REACH + rough
        }
        val known = height.filter { !it.isNaN() }.sorted()
        if (known.isEmpty()) return null
        val level = known[known.size / 2]

        val out = VoxelCloud(c.voxelSize, c.size.coerceAtLeast(1))
        val lift = smooth(FloatArray(w * h) { level - height[it] }, w, h)
        c.forEach(null) { i, x, y, z ->
            val fade = ((level + FADE_END - y) / (FADE_END - FADE_START)).coerceIn(0f, 1f)
            val d = if (fade == 0f) 0f else interpolate(lift, w, h, (x - x0) / CELL - 0.5f, (z - z0) / CELL - 0.5f) * fade
            out.add(0, x, y + d, z, c.r(i), c.g(i), c.b(i), c.weight[i], c.confidence(i))
        }
        out.confirmAll()
        return out
    }

    /** Gaussian mean of the known cells. Where none is near, the value goes to zero. */
    private fun smooth(v: FloatArray, w: Int, h: Int) = FloatArray(w * h) { k ->
        var sum = 0f
        var weight = 0.02f
        for (dz in -4..4) for (dx in -4..4) {
            val x = k % w + dx; val z = k / w + dz
            if (x !in 0 until w || z !in 0 until h || v[z * w + x].isNaN()) continue
            val g = exp(-(dx * dx + dz * dz) / 2f)
            sum += g * v[z * w + x]
            weight += g
        }
        sum / weight
    }

    private fun interpolate(v: FloatArray, w: Int, h: Int, x: Float, z: Float): Float {
        val a = x.coerceIn(0f, w - 1f); val b = z.coerceIn(0f, h - 1f)
        val i = a.toInt().coerceAtMost(maxOf(0, w - 2)); val j = b.toInt().coerceAtMost(maxOf(0, h - 2))
        val i2 = minOf(i + 1, w - 1); val j2 = minOf(j + 1, h - 1)
        val fx = a - i; val fz = b - j
        return (v[j * w + i] * (1 - fx) + v[j * w + i2] * fx) * (1 - fz) + (v[j2 * w + i] * (1 - fx) + v[j2 * w + i2] * fx) * fz
    }

    private const val CELL = 0.15f
    private const val REACH = 0.15f
    private const val BINS = 30
    private const val FADE_START = 0.12f
    private const val FADE_END = 0.35f
}
