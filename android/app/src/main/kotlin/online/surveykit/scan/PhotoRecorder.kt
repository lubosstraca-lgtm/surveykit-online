package online.surveykit.scan

import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.media.Image
import com.google.ar.core.Camera
import com.google.ar.core.Frame
import com.google.ar.core.Pose
import com.google.ar.core.exceptions.DeadlineExceededException
import com.google.ar.core.exceptions.NotYetAvailableException
import com.google.ar.core.exceptions.ResourceExhaustedException
import online.surveykit.scan.core.ColorSource
import online.surveykit.scan.core.DepthFrame
import online.surveykit.scan.core.PhotoSet
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.acos
import kotlin.math.sqrt

/** Saves a photo whenever the phone has moved on and is being held calmly enough for a sharp picture. */
class PhotoRecorder(private val photos: PhotoSet) {
    @Volatile var enabled = false
    @Volatile var count = 0
        private set
    @Volatile var error: String? = null
        private set

    private val writer = Executors.newSingleThreadExecutor()
    private val waiting = AtomicInteger()
    private var next = 0
    private var depths = 0
    private var last: Pose? = null
    private var before: Pose? = null
    private var beforeTime = 0L

    /** Forgets the photos of the previous scan. */
    fun reset() {
        last = null
        before = null
        next = 0
        depths = 0
        count = 0
        error = null
        // Again at the end, as a photo of the old scan may just be finishing.
        writer.execute { photos.clear(); count = 0; error = null }
    }

    fun loadCount() { writer.execute { count = photos.count; next = count } }

    /** GL thread. [poses]: the camera in cloud coordinates, aligned with the cloud and as tracked, column-major. */
    fun offer(frame: Frame, camera: Camera, poses: () -> Pair<FloatArray, FloatArray>) {
        val now = camera.pose
        val previous = before
        val dt = (frame.timestamp - beforeTime) / 1e9f
        before = now
        beforeTime = frame.timestamp
        if (!enabled || error != null || next >= MAX || waiting.get() > 2 || previous == null || dt <= 0) return
        if (distance(now, previous) / dt > CALM_MOVE || angle(now, previous) / dt > CALM_TURN) return
        last?.let { if (distance(now, it) < STEP && angle(now, it) < TURN) return }
        try {
            frame.acquireCameraImage().use { image ->
                val nv21 = nv21(image)
                val w = image.width
                val h = image.height
                val k = camera.imageIntrinsics
                val f = k.focalLength
                val c = k.principalPoint
                val (p, tracked) = poses()
                val time = frame.timestamp
                val n = next++
                last = now
                waiting.incrementAndGet()
                writer.execute {
                    try {
                        photos.file(n).outputStream().buffered().use { YuvImage(nv21, ImageFormat.NV21, w, h, null).compressToJpeg(Rect(0, 0, w, h), 90, it) }
                        photos.add(n, w, h, f[0], f[1], c[0], c[1], p, tracked, time)
                        count++
                    } catch (e: Exception) {
                        error = e.message ?: e.javaClass.simpleName
                    } finally {
                        waiting.decrementAndGet()
                    }
                }
            }
        } catch (e: NotYetAvailableException) {
        } catch (e: ResourceExhaustedException) {
        } catch (e: DeadlineExceededException) {
            // No picture this time; the next frame will do.
        }
    }

    /** GL thread. Keeps a depth image, so that it can be moved when the photos show where the phone really was. */
    fun offerDepth(d: DepthFrame, c: ColorSource, tracked: FloatArray, time: Long) {
        if (!enabled || error != null || depths >= MAX_DEPTHS || waiting.get() > 4) return
        val kept = PhotoSet.Depth.of(d, c, tracked, time)
        depths++
        waiting.incrementAndGet()
        writer.execute {
            try { photos.addDepth(kept) } catch (e: Exception) { error = e.message ?: e.javaClass.simpleName } finally { waiting.decrementAndGet() }
        }
    }

    /** Runs [then] when everything taken so far is on the disk. */
    fun whenWritten(then: () -> Unit) { writer.execute(then) }

    private fun nv21(i: Image): ByteArray {
        val w = i.width
        val h = i.height
        val out = ByteArray(w * h * 3 / 2)
        val y = i.planes[0]
        for (r in 0 until h) { y.buffer.position(r * y.rowStride); y.buffer.get(out, r * w, w) }
        val u = i.planes[1]
        val v = i.planes[2]
        var o = w * h
        val row = ByteArray(w)
        for (r in 0 until h / 2) {
            if (v.pixelStride == 2) {
                // Interleaved chroma: the V plane already reads V, U, V, U...; its last byte may be missing.
                v.buffer.position(r * v.rowStride)
                val n = minOf(w, v.buffer.remaining())
                v.buffer.get(row, 0, n)
                System.arraycopy(row, 0, out, o, n)
                for (x in 0 until w / 2) out[o + 2 * x + 1] = u.buffer.get(r * u.rowStride + x * u.pixelStride)
            } else for (x in 0 until w / 2) {
                out[o + 2 * x] = v.buffer.get(r * v.rowStride + x * v.pixelStride)
                out[o + 2 * x + 1] = u.buffer.get(r * u.rowStride + x * u.pixelStride)
            }
            o += w
        }
        return out
    }

    private fun distance(a: Pose, b: Pose): Float {
        val x = a.tx() - b.tx(); val y = a.ty() - b.ty(); val z = a.tz() - b.tz()
        return sqrt(x * x + y * y + z * z)
    }

    private fun angle(a: Pose, b: Pose): Float {
        val dot = a.qx() * b.qx() + a.qy() * b.qy() + a.qz() * b.qz() + a.qw() * b.qw()
        return 2 * acos(kotlin.math.abs(dot).coerceAtMost(1f))
    }

    private companion object {
        const val MAX = 400
        const val MAX_DEPTHS = 2500
        const val STEP = 0.12f
        const val TURN = 0.17f // 10 degrees
        const val CALM_MOVE = 0.4f // metres per second
        const val CALM_TURN = 0.35f // radians per second
    }
}
