package online.surveykit.scan

import android.media.Image
import android.opengl.GLES30.*
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import com.google.ar.core.Anchor
import com.google.ar.core.Camera
import com.google.ar.core.Coordinates2d
import com.google.ar.core.Frame
import com.google.ar.core.Pose
import com.google.ar.core.Session
import com.google.ar.core.TrackingFailureReason
import com.google.ar.core.TrackingState
import com.google.ar.core.exceptions.CameraNotAvailableException
import com.google.ar.core.exceptions.DeadlineExceededException
import com.google.ar.core.exceptions.NotYetAvailableException
import com.google.ar.core.exceptions.ResourceExhaustedException
import online.surveykit.scan.core.CloudView
import online.surveykit.scan.core.ColorFrame
import online.surveykit.scan.core.DepthFrame
import online.surveykit.scan.core.Fusion
import online.surveykit.scan.core.Picker
import online.surveykit.scan.core.Plane
import online.surveykit.scan.core.Region
import online.surveykit.scan.core.VoxelCloud
import java.nio.ByteOrder
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** Owns the cloud. Everything here except the volatile fields runs on the GL thread. */
class ScanRenderer(private val photos: PhotoRecorder, private val rotation: () -> Int, private val onStatus: (Status) -> Unit) : GLSurfaceView.Renderer {
    class Status(
        val points: Int, val hint: String, val diagnostics: String,
        /** What is on screen, possibly smoothed. */ val cloud: CloudView, /** Changes whenever [cloud] does. */ val version: Int,
        /** As measured. */ val raw: CloudView, val rawVersion: Int,
        val camera: MapView.Camera?, /** x, z pairs */ val path: FloatArray,
    )

    @Volatile var session: Session? = null
    @Volatile var scanning = false
    @Volatile var maxRange = 4f
    @Volatile var orbiting = false
    val orbit = Orbit()
    /** Hides everything outside it in the 3D view. While scanning, all points stay visible. */
    @Volatile var crop: Region? = null
    /** Loaded from disk: its coordinate origin is gone, so it cannot be continued. */
    @Volatile var restored = false
        private set

    @Volatile var pointSize = 1f
    @Volatile var byConfidence = false
    @Volatile var deviceInfo = ""

    /** As measured; scanning adds to it. */
    private var fusion = Fusion(VoxelCloud(0.01f))
    private val cloud get() = fusion.cloud
    private var smoothed: VoxelCloud? = null
    private val shown get() = smoothed ?: cloud
    private var displayChanges = 0

    private var background: CameraBackground? = null
    private var points: PointRenderer? = null
    private var marks: MarkRenderer? = null
    private var measured = listOf<FloatArray>()
    private var orbitMvp: FloatArray? = null
    private var path = FloatArray(0)
    private var mapCamera: MapView.Camera? = null
    private var width = 1
    private var height = 1
    private var anchor: Anchor? = null
    private var frameId = 0
    private var lastPose: Pose? = null
    private var lastDepthTime = 0L
    private var lastNewMs = 0L
    private var depthInfo = "-"
    private var lastFrameTime = 0L
    /** Camera images received from ARCore. */
    @Volatile var frames = 0
        private set

    fun newScan(voxel: Float, align: Boolean, flatFloor: Boolean) = replace(Fusion(VoxelCloud(voxel), align, flatFloor))

    fun restore(saved: VoxelCloud) {
        replace(Fusion(saved))
        restored = true
        fitOrbit()
        orbiting = true
    }

    private fun replace(new: Fusion) {
        scanning = false
        restored = false
        crop = null
        measured = emptyList()
        path = FloatArray(0)
        mapCamera = null
        frameId++
        orbiting = false
        anchor?.detach()
        anchor = null
        lastPose = null
        fusion = new
        show(null)
    }

    fun shownView() = shown.view()
    fun rawView() = cloud.view()
    val rawVersion get() = frameId

    /** [version] says which measured cloud it was made from; an outdated result is ignored. */
    fun showSmoothed(result: VoxelCloud?, version: Int): Boolean {
        if (result != null && (version != frameId || scanning)) return false
        show(result)
        return true
    }

    private fun show(result: VoxelCloud?) {
        smoothed = result
        measured = emptyList()
        displayChanges++
        points?.reset()
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        // Also called after the GL context was lost; the cloud is uploaded again from memory.
        background = CameraBackground()
        points = PointRenderer()
        marks = MarkRenderer()
    }

    override fun onSurfaceChanged(gl: GL10?, w: Int, h: Int) { width = w; height = h }

    override fun onDrawFrame(gl: GL10?) {
        glViewport(0, 0, width, height)
        glClearColor(0.08f, 0.09f, 0.11f, 1f)
        glClear(GL_COLOR_BUFFER_BIT or GL_DEPTH_BUFFER_BIT)
        val s = session ?: return
        val points = points ?: return
        val background = background ?: return
        s.setCameraTextureName(background.texture)
        s.setDisplayGeometry(rotation(), width, height)
        val frame = try { s.update() } catch (e: CameraNotAvailableException) {
            return onStatus(status("Kamera nie je dostupná. Zavri iné aplikácie s kamerou."))
        }
        val camera = frame.camera
        if (frame.timestamp != lastFrameTime) { lastFrameTime = frame.timestamp; frames++ }
        val tracking = camera.trackingState == TrackingState.TRACKING
        if (scanning && smoothed != null) show(null) // new points go to the measured cloud
        if (tracking && scanning) scan(s, frame, camera)
        val a0 = anchor
        if (tracking && scanning && a0 != null) photos.offer(frame, camera) { matrix(a0.pose.inverse().compose(camera.pose)).let { fusion.correct(it) to it } }
        if (tracking) anchor?.let { track(fusion.correct(matrix(it.pose.inverse().compose(camera.displayOrientedPose)))) }
        points.sync(shown, if (orbiting) crop else null, byConfidence)

        val proj = FloatArray(16)
        val view = FloatArray(16)
        val mvp = FloatArray(16)
        if (orbiting) {
            Matrix.perspectiveM(proj, 0, 55f, width / height.toFloat(), orbit.dist * 0.01f, orbit.dist * 20 + 50)
            orbit.view(view)
            Matrix.multiplyMM(mvp, 0, proj, 0, view, 0)
            points.draw(mvp, pointPx(proj), pointSize)
            marks?.draw(mvp, measured)
            orbitMvp = mvp
        } else {
            background.draw(frame)
            val a = anchor
            if (tracking && a != null) {
                val model = FloatArray(16)
                val mv = FloatArray(16)
                camera.getProjectionMatrix(proj, 0, 0.05f, 50f)
                camera.getViewMatrix(view, 0)
                // The camera image follows the tracking, so the correction is taken back for drawing.
                Matrix.multiplyMM(model, 0, matrix(a.pose), 0, fusion.inverse(), 0)
                Matrix.multiplyMM(mv, 0, view, 0, model, 0)
                Matrix.multiplyMM(mvp, 0, proj, 0, mv, 0)
                points.draw(mvp, pointPx(proj), pointSize)
            }
        }
        onStatus(status(hint(camera, tracking)))
    }

    private fun status(hint: String) =
        Status(shown.confirmed, hint, "$depthInfo$deviceInfo, fotky ${photos.count}${photos.error?.let { " ($it)" } ?: ""}", shown.view(), frameId + displayChanges, cloud.view(), frameId, if (orbiting) null else mapCamera, path)

    private fun matrix(p: Pose) = FloatArray(16).also { p.toMatrix(it, 0) }

    private fun track(p: FloatArray) {
        // Where the phone looks; pointed straight down, its top edge shows the direction instead.
        val s = if (p[9] > 0) 1 else -1
        val dx = -p[8] + s * p[4] * abs(p[9])
        val dz = -p[10] + s * p[6] * abs(p[9])
        val x = p[12]
        val z = p[14]
        mapCamera = MapView.Camera(x, z, dx, dz)
        val n = path.size
        if (scanning && (n == 0 || hypot(x - path[n - 2], z - path[n - 1]) > 0.1f)) path += floatArrayOf(x, z)
    }

    /** A tap in the 3D view: first point, second point, then start over. */
    fun measure(x: Float, y: Float, radius: Float) {
        val mvp = orbitMvp ?: return
        val c = shown.view()
        val i = Picker.pick(c, crop, mvp, width, height, x, y, radius)
        if (i < 0) return
        measured = (if (measured.size == 2) emptyList() else measured) + listOf(floatArrayOf(c.x(i), c.y(i), c.z(i)))
    }

    private fun measureText() = when (measured.size) {
        0 -> "Ťukni na dva body a odmeriam ich vzdialenosť"
        1 -> "Ťukni na druhý bod"
        else -> {
            val (a, b) = measured
            val flat = hypot(b[0] - a[0], b[2] - a[2])
            "Vzdialenosť ${metres(hypot(flat, b[1] - a[1]))}\nVodorovne ${metres(flat)}, prevýšenie ${metres(b[1] - a[1], signed = true)}"
        }
    }

    private fun pointPx(proj: FloatArray) = cloud.voxelSize * 1.3f * proj[5] * height / 2

    private fun hint(camera: Camera, tracking: Boolean) = when {
        orbiting -> (if (restored) "Obnovený sken, pokračovať sa v ňom už nedá\n" else "") + measureText()
        !tracking -> when (camera.trackingFailureReason) {
            TrackingFailureReason.INSUFFICIENT_LIGHT -> "Je málo svetla"
            TrackingFailureReason.EXCESSIVE_MOTION -> "Hýb telefónom pomalšie"
            TrackingFailureReason.INSUFFICIENT_FEATURES -> "Namier na členitejší povrch"
            else -> "Hľadám polohu, pomaly hýb telefónom"
        }
        cloud.isFull -> "Sken je plný. Exportuj ho a začni nový."
        !scanning -> if (cloud.confirmed == 0) "Pripravené" else "Pozastavené"
        System.currentTimeMillis() - lastNewMs > 4000 -> "Hýb telefónom do strán, aby vedel odmerať hĺbku"
        else -> "Skenujem"
    }

    private fun scan(session: Session, frame: Frame, camera: Camera) {
        // The cloud hangs on an anchor, so it follows ARCore's corrections of its world map.
        val a = anchor ?: session.createAnchor(Pose.makeTranslation(camera.pose.tx(), camera.pose.ty(), camera.pose.tz())).also { anchor = it }
        if (a.trackingState != TrackingState.TRACKING) return
        try {
            frame.acquireRawDepthImage16Bits().use { depth ->
                if (depth.timestamp == lastDepthTime) return
                lastDepthTime = depth.timestamp
                // Between new measurements ARCore reprojects the last depth to the current camera pose, so the
                // current pose is always the right one. Reprojected images bring nothing new and are skipped.
                val pose = a.pose.inverse().compose(camera.pose)
                if (!movedEnough(pose)) return
                frame.acquireRawDepthConfidenceImage().use { conf ->
                    frame.acquireCameraImage().use { image ->
                        val t = System.nanoTime()
                        val d = depthFrame(depth, conf, camera)
                        val c = colorFrame(image, frame)
                        val p = matrix(pose)
                        fusion.integrate(++frameId, d, c, p, MIN_CONFIDENCE, MIN_RANGE, maxRange)
                        photos.offerDepth(d, c, p, frame.timestamp)
                        lastPose = pose
                        lastNewMs = System.currentTimeMillis()
                        depthInfo = "hĺbka ${depth.width}x${depth.height}, kamera ${image.width}x${image.height}, snímky $frameId, " +
                            "${(System.nanoTime() - t) / 1_000_000} ms, dorovnanie ${(fusion.correction * 100).roundToInt()} cm, zmazané ${fusion.removed}, podlaha ${if (fusion.floorFound) "nájdená" else "-"}"
                    }
                }
            }
        } catch (e: NotYetAvailableException) {
            // Depth from motion needs a moment of movement first.
        } catch (e: ResourceExhaustedException) {
            // Too many images in flight; the next frame will do.
        } catch (e: DeadlineExceededException) {
            // The frame got too old; the next one will do.
        }
    }

    /** Only a changed viewpoint brings new information, and it averages the noise out. */
    private fun movedEnough(p: Pose): Boolean {
        val l = lastPose ?: return true
        val dx = p.tx() - l.tx(); val dy = p.ty() - l.ty(); val dz = p.tz() - l.tz()
        val a = p.zAxis; val b = l.zAxis
        return sqrt(dx * dx + dy * dy + dz * dz) > 0.015f || a[0] * b[0] + a[1] * b[1] + a[2] * b[2] < COS_TURN
    }

    private fun depthFrame(depth: Image, conf: Image, camera: Camera): DepthFrame {
        // Depth images are aligned with the GPU texture, not with the CPU camera image.
        val k = camera.textureIntrinsics
        val sx = depth.width / k.imageDimensions[0].toFloat()
        val sy = depth.height / k.imageDimensions[1].toFloat()
        return DepthFrame(
            depth.width, depth.height, plane(depth, 0), plane(conf, 0),
            k.focalLength[0] * sx, k.focalLength[1] * sy, k.principalPoint[0] * sx, k.principalPoint[1] * sy,
        )
    }

    private fun colorFrame(image: Image, frame: Frame): ColorFrame {
        val out = FloatArray(6)
        frame.transformCoordinates2d(Coordinates2d.TEXTURE_NORMALIZED, floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f), Coordinates2d.IMAGE_PIXELS, out)
        val map = floatArrayOf(out[0], out[1], out[2] - out[0], out[3] - out[1], out[4] - out[0], out[5] - out[1])
        return ColorFrame(image.width, image.height, plane(image, 0), plane(image, 1), plane(image, 2), map)
    }

    private fun plane(i: Image, n: Int) =
        i.planes[n].let { Plane(it.buffer.order(ByteOrder.LITTLE_ENDIAN), it.rowStride, it.pixelStride) }

    fun fitOrbit() {
        val cloud = shown
        val step = maxOf(1, cloud.size / 20000)
        val idx = (0 until cloud.size step step).filter { cloud.isConfirmed(it) && crop?.contains(cloud.x(it), cloud.y(it), cloud.z(it)) != false }
        if (idx.isEmpty()) return
        fun range(f: (Int) -> Float) = idx.map(f).sorted().let { it[(it.size * 0.02).toInt()] to it[(it.size * 0.98).toInt()] }
        val r = listOf(range(cloud::x), range(cloud::y), range(cloud::z))
        orbit.set(r.map { (it.first + it.second) / 2 }, 1.3f * hypot(hypot(r[0].second - r[0].first, r[1].second - r[1].first), r[2].second - r[2].first))
    }

    companion object {
        const val MIN_CONFIDENCE = 128
        private const val MIN_RANGE = 0.2f
        private val COS_TURN = cos(Math.toRadians(1.5)).toFloat()
    }
}

/** Touch controlled camera; written from the UI thread, read from the GL thread. */
class Orbit {
    @Volatile var dist = 3f
        private set
    @Volatile private var yaw = 0.6f
    @Volatile private var pitch = 0.5f
    @Volatile private var target = listOf(0f, 0f, 0f)

    fun set(center: List<Float>, distance: Float) { target = center; dist = maxOf(0.3f, distance); yaw = 0.6f; pitch = 0.5f }
    fun rotate(dx: Float, dy: Float) { yaw -= dx * 0.005f; pitch = (pitch + dy * 0.005f).coerceIn(-1.5f, 1.5f) }
    fun zoom(k: Float) { dist = (dist / k).coerceIn(0.05f, 200f) }

    /** Moves by a fraction of the screen height. */
    fun pan(dx: Float, dy: Float) {
        val k = dist * 1.04f // 2 * tan(55 deg / 2)
        val (sy, cy) = sin(yaw) to cos(yaw)
        val (sp, cp) = sin(pitch) to cos(pitch)
        val right = listOf(cy, 0f, -sy)
        val up = listOf(-sy * sp, cp, -cy * sp)
        target = target.mapIndexed { i, c -> c - right[i] * dx * k + up[i] * dy * k }
    }

    fun view(out: FloatArray) {
        val t = target
        Matrix.setLookAtM(
            out, 0, t[0] + sin(yaw) * cos(pitch) * dist, t[1] + sin(pitch) * dist, t[2] + cos(yaw) * cos(pitch) * dist,
            t[0], t[1], t[2], 0f, 1f, 0f,
        )
    }
}
