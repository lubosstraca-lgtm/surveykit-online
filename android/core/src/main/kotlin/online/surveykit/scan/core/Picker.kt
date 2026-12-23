package online.surveykit.scan.core

/** Finds the point under a finger. */
object Picker {
    /** [mvp] is column-major, ([sx], [sy]) are pixels from the top left. Returns the point's index or -1. */
    fun pick(c: CloudView, region: Region?, mvp: FloatArray, width: Int, height: Int, sx: Float, sy: Float, radius: Float): Int {
        // The nearest surface wins; on that surface, the point closest to the finger.
        var front = Float.MAX_VALUE
        project(c, region, mvp, width, height, sx, sy, radius) { _, w, _ -> front = minOf(front, w) }
        var best = -1
        var bestD = Float.MAX_VALUE
        project(c, region, mvp, width, height, sx, sy, radius) { i, w, d -> if (w < front * 1.03f && d < bestD) { bestD = d; best = i } }
        return best
    }

    private inline fun project(
        c: CloudView, region: Region?, m: FloatArray, width: Int, height: Int, sx: Float, sy: Float, radius: Float,
        f: (i: Int, w: Float, d2: Float) -> Unit,
    ) = c.forEach(region) { i, x, y, z ->
        val w = m[3] * x + m[7] * y + m[11] * z + m[15]
        if (w > 0.01f) {
            val dx = ((m[0] * x + m[4] * y + m[8] * z + m[12]) / w + 1) / 2 * width - sx
            val dy = (1 - (m[1] * x + m[5] * y + m[9] * z + m[13]) / w) / 2 * height - sy
            val d2 = dx * dx + dy * dy
            if (d2 < radius * radius) f(i, w, d2)
        }
    }
}
