package online.surveykit.scan.core

import kotlin.math.abs
import kotlin.math.sqrt

/** Volume between the scanned surface and a reference plane taken from the edge of a region. */
object Volume {
    class Result(
        val area: Float,
        /** Cubic metres above and below the plane, both positive. */
        val above: Float, val below: Float,
        /** Share of the area that was really scanned, the rest is filled in from its surroundings. */
        val scanned: Float,
        /** How well the edge fits the plane, RMS in metres. */
        val edgeError: Float,
    )

    /** [tilted] fits a sloping plane, otherwise it is level at the mean height of the edge. Null = edge not scanned enough. */
    fun compute(c: CloudView, r: Region, tilted: Boolean): Result? {
        val area = r.area
        if (area <= 0f) return null
        val cell = maxOf(c.voxelSize * 2, sqrt((r.maxX - r.minX) * (r.maxZ - r.minZ)) / 300)
        val w = ((r.maxX - r.minX) / cell).toInt() + 1
        val h = ((r.maxZ - r.minZ) / cell).toInt() + 1

        // Surface height of a cell is the mean of its points. On a steep wall that gives a middle height,
        // which keeps the volume unbiased; taking the top points would push every wall outwards.
        val sum = FloatArray(w * h)
        val n = IntArray(w * h)
        c.forEach(r) { _, x, y, z ->
            val k = ((z - r.minZ) / cell).toInt() * w + ((x - r.minX) / cell).toInt()
            sum[k] += y
            n[k]++
        }
        val surface = FloatArray(w * h) { if (n[it] > 0) sum[it] / n[it] else Float.NaN }

        val inside = ArrayList<Int>()
        for (k in surface.indices) if (r.containsPlan(cx(k, w, cell, r), cz(k, w, cell, r))) inside.add(k)
        val measured = inside.count { !surface[it].isNaN() }
        if (inside.isEmpty() || measured == 0) return null

        val rim = maxOf(cell * 2, 0.1f)
        val edge = inside.filter { !surface[it].isNaN() && r.distanceToEdge(cx(it, w, cell, r), cz(it, w, cell, r)) < rim }
        if (edge.size < 10) return null
        val x = { k: Int -> (cx(k, w, cell, r) - r.minX).toDouble() }
        val z = { k: Int -> (cz(k, w, cell, r) - r.minZ).toDouble() }
        var used: List<Int> = edge
        var plane = fit(used, x, z, surface, tilted) ?: return null
        // Once more without outliers, such as a plant standing on the edge.
        val limit = 2.5 * rms(used, plane, x, z, surface)
        used = edge.filter { abs(surface[it] - at(plane, x(it), z(it))) <= limit }
        if (used.size >= 10) plane = fit(used, x, z, surface, tilted) ?: plane else used = edge
        val error = rms(used, plane, x, z, surface)

        fillHoles(surface, inside, w, h)
        var above = 0.0
        var below = 0.0
        for (k in inside) {
            if (surface[k].isNaN()) continue
            val d = surface[k] - at(plane, x(k), z(k))
            if (d > 0) above += d else below -= d
        }
        val perCell = area.toDouble() / inside.size
        return Result(area, (above * perCell).toFloat(), (below * perCell).toFloat(), measured / inside.size.toFloat(), error.toFloat())
    }

    private fun cx(k: Int, w: Int, cell: Float, r: Region) = r.minX + (k % w + 0.5f) * cell
    private fun cz(k: Int, w: Int, cell: Float, r: Region) = r.minZ + (k / w + 0.5f) * cell

    private fun at(p: DoubleArray, x: Double, z: Double) = p[0] * x + p[1] * z + p[2]

    private fun rms(ks: List<Int>, p: DoubleArray, x: (Int) -> Double, z: (Int) -> Double, s: FloatArray) =
        sqrt(ks.sumOf { k -> (s[k] - at(p, x(k), z(k))).let { it * it } } / ks.size)

    /** Least squares y = a x + b z + c. */
    private fun fit(ks: List<Int>, x: (Int) -> Double, z: (Int) -> Double, s: FloatArray, tilted: Boolean): DoubleArray? {
        val mx = ks.sumOf(x) / ks.size
        val mz = ks.sumOf(z) / ks.size
        val my = ks.sumOf { s[it].toDouble() } / ks.size
        if (!tilted) return doubleArrayOf(0.0, 0.0, my)
        var xx = 0.0; var xz = 0.0; var zz = 0.0; var xy = 0.0; var zy = 0.0
        for (k in ks) {
            val dx = x(k) - mx; val dz = z(k) - mz; val dy = s[k] - my
            xx += dx * dx; xz += dx * dz; zz += dz * dz; xy += dx * dy; zy += dz * dy
        }
        val det = xx * zz - xz * xz
        if (det <= 1e-3 * xx * zz) return null // the scanned part of the edge is a single line
        val a = (xy * zz - zy * xz) / det
        val b = (zy * xx - xy * xz) / det
        return doubleArrayOf(a, b, my - a * mx - b * mz)
    }

    /** Grows measured heights into the gaps, one ring of cells at a time. */
    private fun fillHoles(s: FloatArray, inside: List<Int>, w: Int, h: Int) {
        var empty = inside.filter { s[it].isNaN() }
        while (empty.isNotEmpty()) {
            val values = empty.map { k ->
                var sum = 0f; var n = 0
                for (dz in -1..1) for (dx in -1..1) {
                    val col = k % w + dx; val row = k / w + dz
                    if (col in 0 until w && row in 0 until h && !s[row * w + col].isNaN()) { sum += s[row * w + col]; n++ }
                }
                if (n > 0) sum / n else Float.NaN
            }
            for ((i, k) in empty.withIndex()) s[k] = values[i]
            val left = empty.filter { s[it].isNaN() }
            if (left.size == empty.size) return
            empty = left
        }
    }
}
