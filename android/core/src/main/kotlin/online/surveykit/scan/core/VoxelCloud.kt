package online.surveykit.scan.core

import kotlin.math.floor

/**
 * Incremental point cloud with one averaged point per voxel.
 * Not thread safe: mutate from one thread only, and stop mutating while exporting.
 */
class VoxelCloud(val voxelSize: Float, val maxPoints: Int = 3_000_000) {
    var size = 0
        private set
    /** Voxels seen in at least [MIN_HITS] different frames. Others are treated as noise. */
    var confirmed = 0
        private set
    val isFull get() = size >= maxPoints

    private var keys = LongArray(INITIAL)
    private var xyz = FloatArray(INITIAL * 3)
    private var rgb = FloatArray(INITIAL * 3)
    private var weight = FloatArray(INITIAL)
    private var hits = ByteArray(INITIAL)
    private var conf = FloatArray(INITIAL)
    private var lastFrame = IntArray(INITIAL)
    private var misses = ByteArray(INITIAL)
    private var table = IntArray(INITIAL * 2) // index + 1, 0 = empty

    fun x(i: Int) = xyz[i * 3]
    fun y(i: Int) = xyz[i * 3 + 1]
    fun z(i: Int) = xyz[i * 3 + 2]
    fun r(i: Int) = rgb[i * 3].toInt()
    fun g(i: Int) = rgb[i * 3 + 1].toInt()
    fun b(i: Int) = rgb[i * 3 + 2].toInt()
    fun hits(i: Int) = hits[i].toInt() and 0xFF
    /** Mean confidence of the depth measurements, 1..255; 0 = unknown. */
    fun confidence(i: Int) = conf[i].toInt()
    fun isConfirmed(i: Int) = hits(i) >= MIN_HITS

    fun add(frame: Int, x: Float, y: Float, z: Float, r: Int, g: Int, b: Int, w: Float, confidence: Int = 0) {
        val key = pack(cell(x), cell(y), cell(z))
        var slot = slotOf(key, table.size)
        while (true) {
            val e = table[slot]
            if (e == 0) break
            if (keys[e - 1] == key) {
                merge(e - 1, frame, x, y, z, r, g, b, w, confidence)
                return
            }
            slot = (slot + 1) and (table.size - 1)
        }
        if (isFull) return
        if (size == keys.size) {
            grow()
            slot = slotOf(key, table.size)
            while (table[slot] != 0) slot = (slot + 1) and (table.size - 1)
        }
        val i = size++
        table[slot] = i + 1
        keys[i] = key
        xyz[i * 3] = x; xyz[i * 3 + 1] = y; xyz[i * 3 + 2] = z
        rgb[i * 3] = r.toFloat(); rgb[i * 3 + 1] = g.toFloat(); rgb[i * 3 + 2] = b.toFloat()
        weight[i] = w
        hits[i] = 1
        conf[i] = confidence.toFloat()
        lastFrame[i] = frame
    }

    private fun merge(i: Int, frame: Int, x: Float, y: Float, z: Float, r: Int, g: Int, b: Int, w: Float, confidence: Int = 0) {
        val total = weight[i] + w
        val k = w / total
        val p = i * 3
        xyz[p] += (x - xyz[p]) * k
        xyz[p + 1] += (y - xyz[p + 1]) * k
        xyz[p + 2] += (z - xyz[p + 2]) * k
        rgb[p] += (r - rgb[p]) * k
        rgb[p + 1] += (g - rgb[p + 1]) * k
        rgb[p + 2] += (b - rgb[p + 2]) * k
        conf[i] += (confidence - conf[i]) * k
        weight[i] = total
        if (lastFrame[i] != frame) {
            lastFrame[i] = frame
            val h = hits(i)
            if (misses[i] > 0) misses[i]--
            if (h < 255) hits[i] = (h + 1).toByte()
            if (h + 1 == MIN_HITS) confirmed++
        }
    }

    private fun cell(v: Float) = floor(v / voxelSize).toInt()

    private fun pack(a: Int, b: Int, c: Int) =
        ((a + BIAS).toLong() and MASK shl 42) or ((b + BIAS).toLong() and MASK shl 21) or ((c + BIAS).toLong() and MASK)

    private fun slotOf(key: Long, n: Int): Int {
        val h = key * -0x61c8864680b583ebL
        return (h ushr 32).toInt() and (n - 1)
    }

    private fun grow() {
        // Capacity stays a power of two so the table mask works; add() enforces maxPoints.
        val n = keys.size * 2
        keys = keys.copyOf(n)
        xyz = xyz.copyOf(n * 3)
        rgb = rgb.copyOf(n * 3)
        weight = weight.copyOf(n)
        hits = hits.copyOf(n)
        conf = conf.copyOf(n)
        lastFrame = lastFrame.copyOf(n)
        misses = misses.copyOf(n)
        table = buildTable(n * 2)
    }

    private fun buildTable(n: Int): IntArray {
        val t = IntArray(n)
        for (i in 0 until size) {
            var s = slotOf(keys[i], t.size)
            while (t[s] != 0) s = (s + 1) and (t.size - 1)
            t[s] = i + 1
        }
        return t
    }

    /**
     * The camera saw a surface behind this point. After enough such views compared with the views that
     * measured the point, it is dropped: it stays in memory, but has to earn its place again.
     */
    fun miss(i: Int): Boolean {
        if (misses[i] < Byte.MAX_VALUE) misses[i]++
        if (misses[i] < MIN_HITS || misses[i] * 2 <= hits(i)) return false
        if (isConfirmed(i)) confirmed--
        hits[i] = 0
        misses[i] = 0
        weight[i] = 0f // the next measurement replaces the old position
        return true
    }

    /** For clouds made of already reliable points. */
    internal fun confirmAll() {
        hits.fill(MIN_HITS.toByte(), 0, size)
        confirmed = size
    }

    /** Cheap; see [CloudView]. Call on the thread that mutates the cloud. */
    fun view() = CloudView(voxelSize, size, keys, xyz, rgb, weight, hits, conf)

    companion object {
        /** Takes over the arrays of a stored cloud. */
        fun restore(v: CloudView, maxPoints: Int = 3_000_000): VoxelCloud {
            val c = VoxelCloud(v.voxelSize, maxPoints)
            var n = INITIAL
            while (n < v.size) n *= 2
            c.size = v.size
            c.keys = v.keys.copyOf(n)
            c.xyz = v.xyz.copyOf(n * 3)
            c.rgb = v.rgb.copyOf(n * 3)
            c.weight = v.weight.copyOf(n)
            c.hits = v.hits.copyOf(n)
            c.conf = v.conf.copyOf(n)
            c.lastFrame = IntArray(n) { -1 }
            c.misses = ByteArray(n)
            c.table = c.buildTable(n * 2)
            c.confirmed = (0 until v.size).count { v.isConfirmed(it) }
            return c
        }

        const val MIN_HITS = 3
        private const val INITIAL = 1 shl 16
        private const val BIAS = 1 shl 20
        private const val MASK = (1L shl 21) - 1
    }
}

/**
 * The points a [VoxelCloud] had at one moment, readable from other threads without copying.
 * If scanning goes on, single points may show a slightly newer average, which is harmless.
 */
class CloudView(
    val voxelSize: Float, val size: Int,
    internal val keys: LongArray, internal val xyz: FloatArray, internal val rgb: FloatArray,
    internal val weight: FloatArray, internal val hits: ByteArray, internal val conf: FloatArray,
) {
    fun x(i: Int) = xyz[i * 3]
    fun y(i: Int) = xyz[i * 3 + 1]
    fun z(i: Int) = xyz[i * 3 + 2]
    fun r(i: Int) = rgb[i * 3].toInt()
    fun g(i: Int) = rgb[i * 3 + 1].toInt()
    fun b(i: Int) = rgb[i * 3 + 2].toInt()
    fun confidence(i: Int) = conf[i].toInt()
    fun isConfirmed(i: Int) = (hits[i].toInt() and 0xFF) >= VoxelCloud.MIN_HITS

    /** Confirmed points, only those inside [region] if there is one. */
    inline fun forEach(region: Region?, f: (i: Int, x: Float, y: Float, z: Float) -> Unit) {
        for (i in 0 until size) if (isConfirmed(i)) {
            val x = x(i); val y = y(i); val z = z(i)
            if (region == null || region.contains(x, y, z)) f(i, x, y, z)
        }
    }
}
