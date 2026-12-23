package online.surveykit.scan.core

import org.opencv.calib3d.Calib3d
import org.opencv.calib3d.StereoSGBM
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfDMatch
import org.opencv.core.MatOfKeyPoint
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Point
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.features2d.BFMatcher
import org.opencv.features2d.SIFT
import org.opencv.imgcodecs.Imgcodecs
import org.opencv.imgproc.Imgproc
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicInteger
import java.util.stream.IntStream
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Makes a new cloud from the photos of a scan: finds the same spots in several photos, works out from them exactly where
 * the phone was (structure from motion), and measures the depth between pairs of photos (dense stereo). Where that sees
 * nothing, as on plain walls, the phone's own depth images are used, moved to the corrected positions.
 *
 * The OpenCV library must be loaded.
 */
class PhotoRefiner(private val photos: PhotoSet, private val voxelSize: Float, private val maxRange: Float, private val progress: (stage: String, done: Float) -> Boolean) {
    class Result internal constructor(
        val cloud: VoxelCloud, val photosUsed: Int, val photosTotal: Int, val spots: Int,
        /** Typical mismatch in pixels of the photo at the size used. */
        val error: Double,
        /** Largest change of a camera position in metres. */
        val moved: Float, val stereoPoints: Int, val report: String,
        internal val views: List<View>, internal val lens: Lens,
    )

    private class Shot(val photo: PhotoSet.Photo, val view: View, val tracked: View) {
        var xy = FloatArray(0)
        var descriptors = Mat()
        /** fx, fy, cx, cy at the size used for finding spots. */
        var k = DoubleArray(4)
    }

    private val log = StringBuilder()
    private val inUse = Collections.synchronizedMap(IdentityHashMap<Any, Any>())

    /**
     * Every OpenCV object that is not used again after a call has to go through here. Java only sees that its address
     * was read and may free it while OpenCV still works with it, which crashes the app now and then.
     */
    private inline fun <T : Any, R> held(o: T, f: (T) -> R): R {
        inUse[o] = o
        try { return f(o) } finally { inUse.remove(o) }
    }

    private var clock = System.nanoTime()

    private fun step(stage: String, done: Float) { if (!progress(stage, done)) throw CancellationException() }
    private fun lap(what: String) { val t = System.nanoTime(); log.append("$what ${(t - clock) / 100_000_000 / 10f} s; "); clock = t }

    /** Runs on several cores and stays cancellable. */
    private fun parallel(n: Int, stage: String, from: Float, to: Float, f: (Int) -> Unit) {
        val done = AtomicInteger()
        for (start in 0 until n step CHUNK) {
            step(stage, from + (to - from) * start / n)
            IntStream.range(start, min(n, start + CHUNK)).parallel().forEach { f(it); done.incrementAndGet() }
        }
    }

    fun run(): Result {
        val all = photos.photos()
        // More photos cost much more time but add little.
        val step = max(1f, all.size / MAX_PHOTOS.toFloat())
        val shots = (0 until min(all.size, MAX_PHOTOS)).map { all[(it * step).toInt()] }.map { Shot(it, View.of(it.pose), View.of(it.tracked)) }
        if (shots.size < 5) error("je málo fotiek (${shots.size})")
        // The work is split by photo already.
        val threads = Core.getNumThreads()
        Core.setNumThreads(1)
        try {
            return solve(shots, all.size)
        } finally {
            for (s in shots) s.descriptors.release()
            Core.setNumThreads(threads)
        }
    }

    private fun solve(shots: List<Shot>, total: Int): Result {
        parallel(shots.size, "Hľadám body na fotkách", 0f, 0.2f) { findSpots(shots[it]) }
        lap("body")
        val pairs = pairs(shots)
        val matches = arrayOfNulls<IntArray>(pairs.size)
        parallel(pairs.size, "Porovnávam fotky", 0.2f, 0.45f) { matches[it] = match(shots[pairs[it].first], shots[pairs[it].second]) }
        lap("párovanie")
        step("Počítam polohy", 0.45f)
        val before = shots.map { it.view.copy() }
        val ba = BundleAdjuster(shots.map { it.view }, shots.map { it.k }, shots.map { it.tracked })
        tracks(shots, pairs, matches, ba)
        if (ba.start.size < 100) error("na fotkách je málo spoločných bodov")
        val alive = { progress("Počítam polohy", 0.5f) }
        // From coarse to fine: at first the poses are off by many pixels.
        for ((soft, limit) in listOf(12.0 to 80.0, 4.0 to 15.0, 1.0 to 4.0, 1.0 to 2.5)) {
            triangulate(ba, limit)
            ba.run(12, soft, alive)
            step("Počítam polohy", 0.5f)
        }
        triangulate(ba, 2.5)
        lap("polohy")

        val counts = IntArray(shots.size)
        val errors = ArrayList<Double>()
        var spots = 0
        for (p in 0 until ba.start.size - 1) {
            var seen = false
            for (o in ba.start[p] until ba.start[p + 1]) if (ba.used[o]) { counts[ba.obsView[o]]++; seen = true; errors += ba.error(p, o) }
            if (seen) spots++
        }
        val good = counts.map { it >= MIN_SPOTS }
        if (good.count { it } < 5) error("fotky sa nepodarilo pospájať")
        errors.sort()

        val stereo = VoxelCloud(voxelSize)
        dense(shots, ba, good, stereo)
        lap("hĺbka z fotiek")
        step("Dopĺňam hladké miesta", 0.9f)
        val cloud = fill(stereo, shots, good)
        lap("doplnenie")
        val moved = shots.indices.filter { good[it] }.maxOf { i -> sqrt((0..2).sumOf { (shots[i].view.c[it] - before[i].c[it]).let { d -> d * d } }) }.toFloat()
        return Result(cloud, good.count { it }, total, spots, errors[errors.size / 2], moved, stereo.confirmed, log.toString().trimEnd(' ', ';'), shots.map { it.view }, ba.lens)
    }

    // ---- Spots ----

    private fun load(p: PhotoSet.Photo, longest: Int, flags: Int): Mat {
        val m = Imgcodecs.imread(p.file.path, flags)
        if (m.empty()) error("fotka ${p.file.name} sa nedá prečítať")
        val f = longest / max(m.cols(), m.rows()).toDouble()
        if (f < 1) Imgproc.resize(m, m, Size(Math.round(m.cols() * f).toDouble(), Math.round(m.rows() * f).toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
        return m
    }

    private fun intrinsics(p: PhotoSet.Photo, m: Mat): DoubleArray {
        val sx = m.cols() / p.width.toDouble(); val sy = m.rows() / p.height.toDouble()
        return doubleArrayOf(p.fx * sx, p.fy * sy, p.cx * sx, p.cy * sy)
    }

    private fun findSpots(s: Shot) {
        val image = load(s.photo, SPOT_SIZE, Imgcodecs.IMREAD_GRAYSCALE)
        s.k = intrinsics(s.photo, image)
        val keys = MatOfKeyPoint()
        val none = Mat()
        // The low contrast limit matters indoors, where many surfaces are nearly plain.
        held(SIFT.create(MAX_SPOTS, 3, 0.015, 10.0, 1.6)) { it.detectAndCompute(image, none, keys, s.descriptors) }
        val k = keys.toArray()
        s.xy = FloatArray(k.size * 2) { (if (it % 2 == 0) k[it / 2].pt.x else k[it / 2].pt.y).toFloat() + 0.5f }
        if (k.isNotEmpty()) {
            // Square root of the normalized values compares better (RootSIFT).
            val d = s.descriptors
            val row = FloatArray(d.cols())
            for (i in 0 until d.rows()) {
                d.get(i, 0, row)
                val sum = row.sum() + 1e-6f
                for (c in row.indices) row[c] = sqrt(row[c] / sum)
                d.put(i, 0, row)
            }
        }
        image.release(); keys.release(); none.release()
    }

    /** Photos worth comparing: the next few, and others that by the tracking look at the same place. */
    private fun pairs(shots: List<Shot>): List<Pair<Int, Int>> {
        val out = LinkedHashSet<Pair<Int, Int>>()
        for (i in shots.indices) {
            for (j in i + 1..min(shots.size - 1, i + 4)) out += i to j
            val a = shots[i].view
            shots.indices.filter { abs(it - i) > 4 }.mapNotNull { j ->
                val b = shots[j].view
                val turn = a.r[6] * b.r[6] + a.r[7] * b.r[7] + a.r[8] * b.r[8]
                // Compares the places looked at two metres ahead.
                val gap = sqrt((0..2).sumOf { (a.c[it] + 2 * a.r[6 + it] - b.c[it] - 2 * b.r[6 + it]).let { d -> d * d } })
                if (turn < 0.64 || gap > 1.4) null else j to gap + 2 * (1 - turn)
            }.sortedBy { it.second }.let { near ->
                // Not all from one burst.
                val chosen = ArrayList<Int>()
                for ((j, _) in near) if (chosen.size < 5 && chosen.none { abs(it - j) < 3 }) chosen += j
                for (j in chosen) out += min(i, j) to max(i, j)
            }
        }
        return out.toList()
    }

    /** Pairs of spot numbers that look alike and fit one common geometry. */
    private fun match(a: Shot, b: Shot): IntArray {
        if (a.descriptors.rows() < 20 || b.descriptors.rows() < 20) return IntArray(0)
        val found = ArrayList<MatOfDMatch>()
        held(BFMatcher.create(Core.NORM_L2, false)) { it.knnMatch(a.descriptors, b.descriptors, found, 2) }
        val ab = IntArray(a.descriptors.rows()) { -1 }
        // Of several spots that chose the same partner only the closest one keeps it.
        val owner = IntArray(b.descriptors.rows()) { -1 }
        val closest = FloatArray(owner.size) { Float.MAX_VALUE }
        for (m in found) {
            val d = m.toArray()
            m.release()
            if (d.size < 2 || d[0].distance >= 0.8f * d[1].distance || d[0].distance >= closest[d[0].trainIdx]) continue
            val t = d[0].trainIdx
            if (owner[t] >= 0) ab[owner[t]] = -1
            owner[t] = d[0].queryIdx; closest[t] = d[0].distance; ab[d[0].queryIdx] = t
        }
        val both = ab.indices.filter { ab[it] >= 0 }
        if (both.size < 15) return IntArray(0)
        fun normalized(s: Shot, n: List<Int>) = MatOfPoint2f(*Array(n.size) { Point((s.xy[n[it] * 2] - s.k[2]) / s.k[0], (s.xy[n[it] * 2 + 1] - s.k[3]) / s.k[1]) })
        val pa = normalized(a, both); val pb = normalized(b, both.map { ab[it] })
        val mask = Mat()
        val unit = Mat.eye(3, 3, CvType.CV_64F)
        val e = Calib3d.findEssentialMat(pa, pb, unit, Calib3d.RANSAC, 0.999, 2.0 / a.k[0], 1000, mask)
        val ok = ByteArray(both.size)
        if (!mask.empty()) mask.get(0, 0, ok)
        pa.release(); pb.release(); mask.release(); unit.release(); e.release()
        val kept = both.filterIndexed { i, _ -> ok[i].toInt() != 0 }
        return if (kept.size < 15) IntArray(0) else IntArray(kept.size * 2) { if (it % 2 == 0) kept[it / 2] else ab[kept[it / 2]] }
    }

    /** Joins the pairs into spots seen in several photos. */
    private fun tracks(shots: List<Shot>, pairs: List<Pair<Int, Int>>, matches: Array<IntArray?>, ba: BundleAdjuster) {
        val offset = IntArray(shots.size + 1)
        for (i in shots.indices) offset[i + 1] = offset[i] + shots[i].xy.size / 2
        val parent = IntArray(offset.last()) { it }
        fun root(x: Int): Int { var r = x; while (parent[r] != r) { parent[r] = parent[parent[r]]; r = parent[r] }; return r }
        for ((n, p) in pairs.withIndex()) { val m = matches[n]!!; for (i in m.indices step 2) { val x = root(offset[p.first] + m[i]); val y = root(offset[p.second] + m[i + 1]); if (x != y) parent[max(x, y)] = min(x, y) } }
        val groups = HashMap<Int, ArrayList<Int>>()
        val shotOf = IntArray(offset.last())
        for (i in shots.indices) for (k in offset[i] until offset[i + 1]) { shotOf[k] = i; val r = root(k); if (r != k || parent[k] != k) groups.getOrPut(r) { arrayListOf(r) }.add(k) }
        // The same spot twice in one photo means that something got mixed up.
        val clean = groups.values.filter { g -> g.map { shotOf[it] }.toSet().size == g.size }.sortedByDescending { it.size }.take(MAX_TRACKS)
        val start = IntArray(clean.size + 1)
        for (i in clean.indices) start[i + 1] = start[i] + clean[i].size
        val flat = clean.flatten()
        ba.start = start
        ba.points = DoubleArray(clean.size * 3)
        ba.obsView = IntArray(flat.size) { shotOf[flat[it]] }
        ba.obsXy = FloatArray(flat.size * 2) { val k = flat[it / 2]; val s = shotOf[k]; shots[s].xy[(k - offset[s]) * 2 + it % 2] }
        ba.used = BooleanArray(flat.size)
        lookups = Array(flat.size) { shots[ba.obsView[it]] }
    }

    private var lookups = emptyArray<Shot>()

    /** Puts every point where its lines of sight meet and leaves out observations further off than [limit] pixels. */
    private fun triangulate(ba: BundleAdjuster, limit: Double) {
        IntStream.range(0, ba.start.size - 1).parallel().forEach { p ->
            val from = ba.start[p]; val to = ba.start[p + 1]
            val rays = Array(to - from) { ray(ba, from + it) }
            var use = BooleanArray(to - from) { true }
            for (round in 0..1) {
                val m = DoubleArray(9); val b = DoubleArray(3)
                for (i in rays.indices) if (use[i]) {
                    val d = rays[i]; val c = ba.views[ba.obsView[from + i]].c
                    for (r in 0..2) for (s in 0..2) { val q = (if (r == s) 1.0 else 0.0) - d[r] * d[s]; m[r * 3 + s] += q; b[r] += q * c[s] }
                }
                solve3(m, b)?.copyInto(ba.points, p * 3)
                val next = BooleanArray(use.size) { ba.error(p, from + it) < limit }
                if (next.contentEquals(use) || round == 1) { use = next; break }
                use = next
                if (use.count { it } < 2) break
            }
            var widest = 1.0
            for (i in rays.indices) if (use[i]) for (j in 0 until i) if (use[j]) widest = min(widest, rays[i][0] * rays[j][0] + rays[i][1] * rays[j][1] + rays[i][2] * rays[j][2])
            // Lines that are nearly parallel say nothing about the distance.
            val fine = use.count { it } >= 2 && widest < COS_NARROW
            for (i in use.indices) ba.used[from + i] = fine && use[i]
        }
    }

    private fun ray(ba: BundleAdjuster, o: Int): DoubleArray {
        val k = lookups[o].k
        val (x, y) = undistort(ba.lens, (ba.obsXy[o * 2] - k[2]) / k[0], (ba.obsXy[o * 2 + 1] - k[3]) / k[1])
        val r = ba.views[ba.obsView[o]].r
        val d = doubleArrayOf(r[0] * x + r[3] * y + r[6], r[1] * x + r[4] * y + r[7], r[2] * x + r[5] * y + r[8])
        val n = sqrt(d.sumOf { it * it })
        for (i in 0..2) d[i] /= n
        return d
    }

    private fun undistort(l: Lens, u: Double, v: Double): Pair<Double, Double> {
        var x = u / l.scale; var y = v / l.scale
        repeat(5) { val q = x * x + y * y; val d = l.scale * (1 + l.k1 * q + l.k2 * q * q); x = u / d; y = v / d }
        return x to y
    }

    private fun solve3(m: DoubleArray, b: DoubleArray): DoubleArray? {
        fun det(a: DoubleArray) = a[0] * (a[4] * a[8] - a[5] * a[7]) - a[1] * (a[3] * a[8] - a[5] * a[6]) + a[2] * (a[3] * a[7] - a[4] * a[6])
        val d = det(m)
        if (abs(d) < 1e-9) return null
        return DoubleArray(3) { c -> det(DoubleArray(9) { if (it % 3 == c) b[it / 3] else m[it] }) / d }
    }

    // ---- Dense depth ----

    private class Job(val a: Int, val b: Int, val near: Double, val far: Double)

    private fun dense(shots: List<Shot>, ba: BundleAdjuster, good: List<Boolean>, out: VoxelCloud) {
        val jobs = jobs(shots, ba, good)
        val ready = arrayOfNulls<Measured>(CHUNK)
        for (start in jobs.indices step CHUNK) {
            step("Počítam hĺbku z fotiek", 0.5f + 0.4f * start / jobs.size)
            val n = min(CHUNK, jobs.size - start)
            IntStream.range(0, n).parallel().forEach { ready[it] = stereo(shots[jobs[start + it].a], shots[jobs[start + it].b], jobs[start + it], ba.lens) }
            for (i in 0 until n) ready[i]?.let { DepthProjector.integrate(out, start + i, it.depth, it.color, it.pose, 1, 0.2f, maxRange) }
        }
        log.append("${jobs.size} dvojíc; ")
    }

    /** For each photo the two partners from which the depth can be seen best. */
    private fun jobs(shots: List<Shot>, ba: BundleAdjuster, good: List<Boolean>): List<Job> {
        val seen = Array(shots.size) { ArrayList<Int>() }
        for (p in 0 until ba.start.size - 1) for (o in ba.start[p] until ba.start[p + 1]) if (ba.used[o]) seen[ba.obsView[o]] += p
        val sets = seen.map { it.toHashSet() }
        val out = LinkedHashMap<Pair<Int, Int>, Job>()
        for (i in shots.indices) {
            if (!good[i]) continue
            val a = shots[i].view
            val depths = seen[i].map { p -> (0..2).sumOf { a.r[6 + it] * (ba.points[p * 3 + it] - a.c[it]) } }.filter { it > 0.1 }.sorted()
            if (depths.size < MIN_SPOTS) continue
            val middle = depths[depths.size / 2]
            shots.indices.filter { it != i && good[it] }.mapNotNull { j ->
                val b = shots[j].view
                val base = DoubleArray(3) { b.c[it] - a.c[it] }
                val length = sqrt(base.sumOf { it * it })
                val ratio = length / middle
                if (ratio < 0.04 || ratio > 0.35) return@mapNotNull null
                val turn = (0..2).sumOf { a.r[6 + it] * b.r[6 + it] }
                // Moving straight ahead shows hardly any depth.
                val ahead = max(abs((0..2).sumOf { a.r[6 + it] * base[it] }), abs((0..2).sumOf { b.r[6 + it] * base[it] })) / length
                if (turn < 0.9 || ahead > 0.6) return@mapNotNull null
                val common = seen[j].count { it in sets[i] }
                if (common < 15) return@mapNotNull null
                val quality = min(ratio, 0.12) / 0.12 * min(1.0, 0.2 / ratio)
                j to common * quality * (1 - ahead * ahead)
            }.sortedByDescending { it.second }.take(3).forEach { (j, _) ->
                val key = min(i, j) to max(i, j)
                if (key !in out) out[key] = Job(i, j, depths[(depths.size * 0.02).toInt()] * 0.7, min(maxRange.toDouble(), depths[(depths.size * 0.98).toInt()] * 1.5))
            }
        }
        val list = out.values.toList()
        val step = max(1f, list.size / MAX_JOBS.toFloat())
        return List(min(list.size, MAX_JOBS)) { list[(it * step).toInt()] }
    }

    private class Measured(val depth: DepthFrame, val color: RgbFrame, val pose: FloatArray)

    /**
     * Turns both photos so that the same point lies in the same row, finds how far it shifts, and gets the depth from that.
     * Works for any direction of the step between the photos, sideways or up.
     */
    private fun stereo(a: Shot, b: Shot, job: Job, lens: Lens): Measured? {
        val base = DoubleArray(3) { b.view.c[it] - a.view.c[it] }
        val length = sqrt(base.sumOf { it * it })
        val e1 = DoubleArray(3) { base[it] / length }
        val ahead = DoubleArray(3) { a.view.r[6 + it] + b.view.r[6 + it] }
        val along = (0..2).sumOf { ahead[it] * e1[it] }
        val e3 = DoubleArray(3) { ahead[it] - along * e1[it] }.let { v -> val n = sqrt(v.sumOf { it * it }); DoubleArray(3) { v[it] / n } }
        val e2 = doubleArrayOf(e3[1] * e1[2] - e3[2] * e1[1], e3[2] * e1[0] - e3[0] * e1[2], e3[0] * e1[1] - e3[1] * e1[0])
        val r = e1 + e2 + e3

        val color = load(a.photo, STEREO_SIZE, Imgcodecs.IMREAD_COLOR)
        val other = load(b.photo, STEREO_SIZE, Imgcodecs.IMREAD_GRAYSCALE)
        val trash = arrayListOf(color, other)
        try {
            val ka = intrinsics(a.photo, color); val kb = intrinsics(b.photo, other)
            val f = ka[0] * lens.scale
            // The part of the turned view that photo a covers.
            val q = M3.mul(r, M3.transposed(a.view.r))
            var x0 = 1e9; var x1 = -1e9; var y0 = 1e9; var y1 = -1e9
            for (i in 0..8) for (j in 0..8) if (i % 8 == 0 || j % 8 == 0) {
                val (u, v) = undistort(lens, (color.cols() * i / 8.0 - ka[2]) / ka[0], (color.rows() * j / 8.0 - ka[3]) / ka[1])
                val p = M3.apply(q, u, v, 1.0)
                if (p[2] < 0.2) return null
                x0 = min(x0, p[0] / p[2]); x1 = max(x1, p[0] / p[2]); y0 = min(y0, p[1] / p[2]); y1 = max(y1, p[1] / p[2])
            }
            val w = min(((x1 - x0) * f).toInt(), STEREO_SIZE * 3 / 2); val h = min(((y1 - y0) * f).toInt(), STEREO_SIZE * 3 / 2)
            val cx = -x0 * f; val cy = -y0 * f
            val least = floor(f * length / job.far).toInt()
            val span = ((f * length / job.near - least) / 16).toInt() * 16 + 16
            if (w < 64 || h < 64 || span > 256 || span > w / 2) return null

            fun turned(image: Mat, s: Shot, k: DoubleArray): Mat {
                val map = FloatArray(w * h * 2)
                val back = M3.mul(s.view.r, M3.transposed(r))
                for (y in 0 until h) for (x in 0 until w) {
                    val px = (x + 0.5 - cx) / f; val py = (y + 0.5 - cy) / f
                    val z = back[6] * px + back[7] * py + back[8]
                    val u = (back[0] * px + back[1] * py + back[2]) / z; val v = (back[3] * px + back[4] * py + back[5]) / z
                    val o = (y * w + x) * 2
                    if (z < 0.1) { map[o] = -10f; map[o + 1] = -10f; continue }
                    val t = u * u + v * v
                    val d = lens.scale * (1 + lens.k1 * t + lens.k2 * t * t)
                    map[o] = (k[0] * d * u + k[2] - 0.5).toFloat(); map[o + 1] = (k[1] * d * v + k[3] - 0.5).toFloat()
                }
                val m = Mat(h, w, CvType.CV_32FC2).also { it.put(0, 0, map); trash += it }
                val out = Mat().also { trash += it }
                val none = Mat().also { trash += it }
                Imgproc.remap(image, out, m, none, Imgproc.INTER_LINEAR, Core.BORDER_CONSTANT, Scalar(0.0, 0.0, 0.0))
                return out
            }
            val left = turned(color, a, ka); val right = turned(other, b, kb)
            val gray = Mat().also { trash += it }
            Imgproc.cvtColor(left, gray, Imgproc.COLOR_BGR2GRAY)
            val shift = Mat().also { trash += it }
            val block = 5
            held(StereoSGBM.create(least, span, block, 8 * block * block, 32 * block * block, 1, 31, 10, 100, 2, StereoSGBM.MODE_SGBM_3WAY)) { it.compute(gray, right, shift) }

            val s = ShortArray(w * h); shift.get(0, 0, s)
            val g = ByteArray(w * h); gray.get(0, 0, g)
            val g2 = ByteArray(w * h); right.get(0, 0, g2)
            val rgb = ByteArray(w * h * 3); left.get(0, 0, rgb)
            for (i in 0 until w * h) { val t = rgb[i * 3]; rgb[i * 3] = rgb[i * 3 + 2]; rgb[i * 3 + 2] = t }
            val depth = ByteBuffer.allocate(w * h * 2).order(ByteOrder.LITTLE_ENDIAN)
            val sure = ByteArray(w * h)
            for (y in 0 until h) for (x in 0 until w) {
                val i = y * w + x
                val d = s[i] / 16.0
                val there = (x - d).toInt()
                if (d < least || d <= 0.5 || there !in 0 until w || g[i].toInt() == 0 || g2[y * w + there].toInt() == 0) continue
                val mm = f * length / d * 1000
                if (mm > 65000) continue
                depth.putShort(i * 2, mm.toInt().toShort())
                sure[i] = -1
            }
            // The pose of the turned camera; it stands where photo a was taken.
            val pose = View(r, a.view.c).toPose()
            return Measured(DepthFrame(w, h, Plane(depth, w * 2, 2), Plane(ByteBuffer.wrap(sure), w, 1), f.toFloat(), f.toFloat(), cx.toFloat(), cy.toFloat()), RgbFrame(w, h, rgb), pose)
        } finally {
            for (m in trash) m.release()
        }
    }

    // ---- The phone's own depth ----

    /** The stereo points plus the depth images wherever there are no stereo points. */
    private fun fill(stereo: VoxelCloud, shots: List<Shot>, good: List<Boolean>): VoxelCloud {
        val fixed = shots.filterIndexed { i, _ -> good[i] }
        val rough = VoxelCloud(voxelSize)
        var n = 0
        photos.forEachDepth { d ->
            if (n % 20 == 0) step("Dopĺňam hladké miesta", 0.9f + min(0.09f, n * 0.0001f))
            DepthProjector.integrate(rough, n++, d.depth, d.color, corrected(fixed, View.of(d.tracked), d.time).toPose(), 128, 0.2f, maxRange)
        }
        log.append("$n hĺbkových snímok; ")
        val out = VoxelCloud(voxelSize, 4_000_000)
        val near = MomentGrid(NEAR)
        val s = stereo.view()
        s.forEach(null) { i, x, y, z -> near.add(x, y, z, 1f); out.add(0, x, y, z, s.r(i), s.g(i), s.b(i), s.weight[i], s.confidence(i)) }
        val enough = (NEAR / voxelSize).let { it * it } * 0.3f
        val v = rough.view()
        v.forEach(null) { i, x, y, z ->
            var count = 0
            val a = floor(x / NEAR).toInt(); val b = floor(y / NEAR).toInt(); val c = floor(z / NEAR).toInt()
            for (da in -1..1) for (db in -1..1) for (dc in -1..1) { val k = near.find(a + da, b + db, c + dc); if (k >= 0) count += near.count[k] }
            if (count < enough) out.add(0, x, y, z, v.r(i), v.g(i), v.b(i), v.weight[i], v.confidence(i))
        }
        out.confirmAll()
        return out
    }

    /** Between two photos the correction changes gradually from one to the other. */
    private fun corrected(shots: List<Shot>, tracked: View, time: Long): View {
        val after = shots.indexOfFirst { it.photo.time >= time }.let { if (it < 0) shots.size - 1 else it }
        val a = shots[max(0, after - 1)]; val b = shots[after]
        val k = if (a === b) 0.0 else ((time - a.photo.time) / (b.photo.time - a.photo.time).toDouble()).coerceIn(0.0, 1.0)
        // The correction as a turn in the cloud, and where it puts the camera.
        fun turn(s: Shot) = M3.mul(M3.transposed(s.view.r), s.tracked.r)
        val ta = turn(a); val tb = turn(b)
        fun place(s: Shot, t: DoubleArray): DoubleArray { val d = M3.apply(t, tracked.c[0] - s.tracked.c[0], tracked.c[1] - s.tracked.c[1], tracked.c[2] - s.tracked.c[2]); return DoubleArray(3) { s.view.c[it] + d[it] } }
        val pa = place(a, ta); val pb = place(b, tb)
        val w = M3.log(M3.mul(tb, M3.transposed(ta)))
        val t = M3.mul(M3.exp(w[0] * k, w[1] * k, w[2] * k), ta)
        return View(M3.mul(tracked.r, M3.transposed(t)), DoubleArray(3) { pa[it] + (pb[it] - pa[it]) * k })
    }

    private companion object {
        const val MAX_PHOTOS = 250
        const val MAX_JOBS = 400
        const val CHUNK = 16
        const val SPOT_SIZE = 960
        const val STEREO_SIZE = 800
        const val MAX_SPOTS = 1800
        const val MAX_TRACKS = 40_000
        const val MIN_SPOTS = 25
        const val COS_NARROW = 0.9996 // 1.6 degrees
        const val NEAR = 0.04f
    }
}
