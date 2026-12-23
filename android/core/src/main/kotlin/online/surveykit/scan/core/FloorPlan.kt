package online.surveykit.scan.core

import java.io.OutputStream
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.floor

/**
 * The cloud seen from above. Row 0 lies at [minZ], which is the far side when the scan started,
 * so the plan reads with the starting direction up.
 */
class FloorPlan private constructor(
    val minX: Float, val minZ: Float, val cell: Float, val width: Int, val height: Int,
    /** One of [EMPTY], [WEAK] (seen, but not reliably yet), [SPARSE], [FULL] per cell. */
    val cells: ByteArray,
    val minY: Float, val maxY: Float,
) {
    /** Occupied cells as points, in the same coordinates as the exported cloud. */
    fun writeDxf(region: Region?, out: OutputStream) {
        val w = out.bufferedWriter(Charsets.US_ASCII)
        fun f(v: Float) = String.format(Locale.US, "%.4f", v)
        w.write("0\nSECTION\n2\nENTITIES\n")
        for (row in 0 until height) for (col in 0 until width) if (cells[row * width + col] >= SPARSE)
            w.write("0\nPOINT\n8\nPODORYS\n10\n${f(minX + (col + 0.5f) * cell)}\n20\n${f(-(minZ + (row + 0.5f) * cell))}\n30\n0.0\n")
        if (region != null) {
            w.write("0\nPOLYLINE\n8\nOBLAST\n66\n1\n70\n1\n10\n0.0\n20\n0.0\n30\n0.0\n")
            for (i in region.xs.indices) w.write("0\nVERTEX\n8\nOBLAST\n10\n${f(region.xs[i])}\n20\n${f(-region.zs[i])}\n30\n0.0\n")
            w.write("0\nSEQEND\n8\nOBLAST\n")
        }
        w.write("0\nENDSEC\n0\nEOF\n")
        w.flush()
    }

    companion object {
        const val EMPTY: Byte = 0
        const val WEAK: Byte = 1
        const val SPARSE: Byte = 2
        const val FULL: Byte = 3

        /** [slice] limits the heights shown. The plan has at most [maxCells] cells along its longer side. */
        fun build(c: CloudView, slice: ClosedFloatingPointRange<Float>?, maxCells: Int): FloorPlan? {
            var x0 = Float.MAX_VALUE; var x1 = -Float.MAX_VALUE
            var y0 = Float.MAX_VALUE; var y1 = -Float.MAX_VALUE
            var z0 = Float.MAX_VALUE; var z1 = -Float.MAX_VALUE
            c.forEach(null) { _, x, y, z ->
                x0 = minOf(x0, x); x1 = maxOf(x1, x); y0 = minOf(y0, y); y1 = maxOf(y1, y); z0 = minOf(z0, z); z1 = maxOf(z1, z)
            }
            if (x0 > x1) return null
            // Whole voxels per cell, aligned with them. Otherwise false gaps would appear in stripes.
            val v = c.voxelSize
            x0 = floor(x0 / v) * v
            z0 = floor(z0 / v) * v
            val cell = v * maxOf(1f, ceil(maxOf(x1 - x0, z1 - z0) / v / (maxCells - 1)))
            val w = ((x1 - x0) / cell).toInt() + 1
            val h = ((z1 - z0) / cell).toInt() + 1
            val n = IntArray(w * h)
            val cells = ByteArray(w * h)
            for (i in 0 until c.size) {
                val x = c.x(i); val z = c.z(i)
                if (x < x0 || x > x1 || z < z0 || z > z1 || (slice != null && c.y(i) !in slice)) continue
                val k = ((z - z0) / cell).toInt() * w + ((x - x0) / cell).toInt()
                if (c.isConfirmed(i)) n[k]++ else cells[k] = WEAK
            }
            // Density is judged over blocks at least four voxels wide, otherwise a fine plan would show thin
            // places as good ones with gaps. A flat floor has one point per voxel, walls and furniture more.
            val block = ceil(4 * v / cell).toInt()
            val bw = (w - 1) / block + 1
            val sums = IntArray(bw * ((h - 1) / block + 1))
            for (k in n.indices) sums[k / w / block * bw + k % w / block] += n[k]
            val full = (cell / v * block).let { it * it } * 0.6f
            for (k in n.indices) if (n[k] > 0)
                cells[k] = if (slice != null || sums[k / w / block * bw + k % w / block] >= full) FULL else SPARSE
            return FloorPlan(x0, z0, cell, w, h, cells, y0, y1)
        }
    }
}
