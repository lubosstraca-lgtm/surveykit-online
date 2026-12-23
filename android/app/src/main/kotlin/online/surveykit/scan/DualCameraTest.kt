package online.surveykit.scan

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import java.util.Collections
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.hypot

/** Really tries to run two rear cameras at once, because what a phone claims to support and what it allows differ. */
class DualCameraTest(context: Context) {
    private val manager = context.getSystemService(CameraManager::class.java)
    private val report = StringBuilder("${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}\n")
    private val thread = HandlerThread("cameras").apply { start() }
    private val handler = Handler(thread.looper)

    private val rear = manager.cameraIdList.filter { of(it).get(CameraCharacteristics.LENS_FACING) == CameraMetadata.LENS_FACING_BACK }

    private fun of(id: String) = manager.getCameraCharacteristics(id)

    /** Focal length as on a 35 mm camera; tells the lenses apart. */
    private fun lens(id: String): Int = runCatching {
        val c = of(id)
        val s = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)!!
        (c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)!![0] * 43.27f / hypot(s.width, s.height)).toInt()
    }.getOrDefault(0)

    private fun parts(id: String): List<String> {
        if (Build.VERSION.SDK_INT < 28) return emptyList()
        val c = of(id)
        val logical = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA) == true
        return if (logical) c.physicalCameraIds.sorted() else emptyList()
    }

    private fun line(s: String) { report.append(s).append('\n') }

    /** First part, while ARCore is running on [arCamera]. [arFrames] counts the frames it got so far. */
    fun besideArCore(arCamera: String, arFrames: () -> Int) {
        line("\nZadné kamery")
        for (id in rear) {
            line("$id: ${lens(id)} mm" + parts(id).let { p -> if (p.isEmpty()) "" else ", spája " + p.joinToString { "$it (${lens(it)} mm${place(it)})" } })
        }
        if (Build.VERSION.SDK_INT >= 30) line("súbežné podľa systému: " + manager.concurrentCameraIds.joinToString { it.sorted().joinToString("+") }.ifEmpty { "žiadne" })
        line("\nPopri ARCore (kamera $arCamera)")
        val others = rear.filter { it != arCamera }
        if (others.isEmpty()) line("iná zadná kamera nie je")
        for (id in others) {
            val before = arFrames()
            val r = stream(listOf(id to null), listOf(id))
            line("$id: $r, ARCore za ten čas ${arFrames() - before} snímok")
        }
    }

    /** Second part, when ARCore has let go of the camera. */
    fun alone() {
        line("\nBez ARCore, jedna spojená kamera")
        var tried = false
        for (id in rear) {
            val p = parts(id)
            for (i in p.indices) for (j in 0 until i) { tried = true; line("$id/${p[j]}+${p[i]}: " + stream(listOf(id to p[j], id to p[i]), listOf(id))) }
        }
        if (!tried) line("telefón ju neponúka")
        line("\nBez ARCore, dve samostatné")
        if (rear.size < 2) line("telefón ich neponúka")
        for (i in rear.indices) for (j in 0 until i) line("${rear[j]}+${rear[i]}: " + stream(listOf(rear[j] to null, rear[i] to null), listOf(rear[j], rear[i])))
    }

    fun finish(): String { thread.quitSafely(); return report.toString() }

    private fun place(id: String): String {
        val t = runCatching { of(id).get(CameraCharacteristics.LENS_POSE_TRANSLATION) }.getOrNull() ?: return ""
        return String.format(Locale.US, ", poloha %.1f %.1f %.1f mm", t[0] * 1000, t[1] * 1000, t[2] * 1000)
    }

    /** Streams from all [sources] (camera, part of it) for two seconds and tells what arrived. */
    @SuppressLint("MissingPermission") // the app does not get here without it
    private fun stream(sources: List<Pair<String, String?>>, open: List<String>): String {
        val devices = ArrayList<CameraDevice>()
        val readers = ArrayList<ImageReader>()
        val times = sources.map { Collections.synchronizedList(ArrayList<Long>()) }
        try {
            for (id in open) {
                val done = CountDownLatch(1)
                var problem: String? = "neotvorila sa"
                manager.openCamera(id, object : CameraDevice.StateCallback() {
                    override fun onOpened(d: CameraDevice) { devices += d; problem = null; done.countDown() }
                    override fun onDisconnected(d: CameraDevice) { d.close(); problem = "systém ju odpojil"; done.countDown() }
                    override fun onError(d: CameraDevice, error: Int) { d.close(); problem = "chyba $error"; done.countDown() }
                }, handler)
                done.await(4, TimeUnit.SECONDS)
                problem?.let { return "nejde, kamera $id: $it" }
            }
            sources.forEachIndexed { i, (id, part) ->
                val size = size(part ?: id) ?: size(id) ?: return "nejde, chýba spoločná veľkosť obrazu"
                readers += ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 3).apply {
                    setOnImageAvailableListener({ r -> r.acquireLatestImage()?.use { times[i] += it.timestamp } }, handler)
                }
            }
            var claim = ""
            for (d in devices) {
                val mine = sources.indices.filter { sources[it].first == d.id }
                val outputs = mine.map { i -> OutputConfiguration(readers[i].surface).apply { sources[i].second?.let { if (Build.VERSION.SDK_INT >= 28) setPhysicalCameraId(it) } } }
                val done = CountDownLatch(1)
                var session: CameraCaptureSession? = null
                val callback = object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) { session = s; done.countDown() }
                    override fun onConfigureFailed(s: CameraCaptureSession) { done.countDown() }
                }
                if (Build.VERSION.SDK_INT >= 28) {
                    val c = SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outputs, { handler.post(it) }, callback)
                    if (Build.VERSION.SDK_INT >= 29) claim = runCatching { if (d.isSessionConfigurationSupported(c)) "" else ", hoci to telefón neuvádza" }.getOrDefault("")
                    d.createCaptureSession(c)
                } else @Suppress("DEPRECATION") d.createCaptureSessionByOutputConfigurations(outputs, callback, handler)
                done.await(4, TimeUnit.SECONDS)
                val s = session ?: return "nejde, telefón odmietol nastavenie"
                val request = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply { for (i in mine) addTarget(readers[i].surface) }.build()
                s.setRepeatingRequest(request, null, handler)
            }
            Thread.sleep(2000)
            val got = times.map { synchronized(it) { it.toList() } }
            if (got.any { it.size < 5 }) return "nejde, snímky: " + got.joinToString(" + ") { "${it.size}" }
            val apart = if (got.size < 2) "" else {
                val gaps = got[0].map { t -> got[1].minOf { abs(it - t) } }.sorted()
                String.format(Locale.US, ", časový rozdiel %.1f ms", gaps[gaps.size / 2] / 1e6)
            }
            return "IDE, snímky: " + got.joinToString(" + ") { "${it.size}" } + apart + claim
        } catch (e: Exception) {
            return "nejde, ${e.javaClass.simpleName}: ${e.message ?: ""}".take(160)
        } finally {
            for (d in devices) runCatching { d.close() }
            Thread.sleep(400) // the system needs a moment to free the camera
            for (r in readers) r.close()
        }
    }

    private fun size(id: String): Size? = runCatching {
        of(id).get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!.getOutputSizes(ImageFormat.YUV_420_888)
            .filter { it.width in 640..1300 && it.width * 3 == it.height * 4 }.minByOrNull { it.width }
    }.getOrNull()
}
