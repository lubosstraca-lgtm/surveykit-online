package online.surveykit.scan.core

import java.util.stream.IntStream

/**
 * Clean-up of a finished scan. Phone depth is off by a slightly different amount in every frame, so a flat
 * surface ends up as a slab several centimetres thick. Each pass moves the points towards the plane that fits
 * their surroundings and averages the thinned layer into voxels again. Lonely points and small floating
 * clusters are dropped. What bends clearly more than the rest of the scan (corners, thin objects) is left alone.
 */
object Smoother {
    /** [radius] is the size of the surroundings in metres. Details smaller than that get softer. */
    fun smooth(c: CloudView, radius: Float, passes: Int = 3): VoxelCloud {
        var cloud = pass(c, radius)
        repeat(passes - 1) { cloud = pass(cloud.view(), radius) }
        return cloud
    }

    private fun pass(c: CloudView, radius: Float): VoxelCloud {
        val cell = maxOf(radius, c.voxelSize * 3) / 1.5f
        val grid = MomentGrid(cell)
        val cellOf = IntArray(c.size) { -1 }
        c.forEach(null) { i, x, y, z -> cellOf[i] = grid.add(x, y, z, c.weight[i]) }
        val keep = solidCells(grid)
        val shift = FloatArray(c.size * 3)
        val bend = FloatArray(c.size) { Float.NaN }
        IntStream.range(0, c.size / BLOCK + 1).parallel().forEach { block ->
            val fit = PlaneFit(grid)
            for (i in block * BLOCK until minOf(c.size, (block + 1) * BLOCK)) {
                val k = cellOf[i]
                if (k >= 0 && keep[k]) {
                    fit.at(c.x(i), c.y(i), c.z(i))
                    bend[i] = fit.bend
                    for (a in 0..2) shift[i * 3 + a] = fit.distance * fit.normal[a]
                }
            }
        }
        // A noisy scan looks bent everywhere, so corners are told apart by comparing with the usual bend.
        // As the passes make the surfaces thinner, this limit gets stricter by itself.
        val step = c.size / 50_000 + 1
        val usual = (0 until c.size step step).map { bend[it] }.filter { !it.isNaN() }.sorted().let { if (it.isEmpty()) 0f else it[it.size / 2] }
        val limit = usual * 1.5f + CORNER
        val out = VoxelCloud(c.voxelSize, c.size.coerceAtLeast(1))
        for (i in 0 until c.size) if (!bend[i].isNaN()) {
            val k = ((limit - bend[i]) / (limit * 0.4f)).coerceIn(0f, 1f)
            out.add(0, c.x(i) + k * shift[i * 3], c.y(i) + k * shift[i * 3 + 1], c.z(i) + k * shift[i * 3 + 2], c.r(i), c.g(i), c.b(i), c.weight[i], c.confidence(i))
        }
        out.confirmAll()
        return out
    }

    /** False for cells with hardly anything around them and for small clusters hanging in the air. */
    private fun solidCells(g: MomentGrid): BooleanArray {
        val n = g.size
        if (n == 0) return BooleanArray(0)
        val around = IntArray(n)
        for (k in 0 until n) g.neighbours(k) { around[k] += g.count[it] }
        val limit = around.copyOf().also { it.sort() }[n / 2] * 0.1f
        val keep = BooleanArray(n) { around[it] >= limit }
        val seen = BooleanArray(n)
        val group = IntArray(n)
        for (start in 0 until n) if (keep[start] && !seen[start]) {
            var found = 1
            var next = 0
            group[0] = start
            seen[start] = true
            while (next < found) g.neighbours(group[next++]) { if (keep[it] && !seen[it]) { seen[it] = true; group[found++] = it } }
            if (found < MIN_CLUSTER) for (i in 0 until found) keep[group[i]] = false
        }
        return keep
    }

    private const val CORNER = 0.06f
    private const val BLOCK = 4096
    private const val MIN_CLUSTER = 8
}
