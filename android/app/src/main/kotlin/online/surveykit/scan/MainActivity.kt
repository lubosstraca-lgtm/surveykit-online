package online.surveykit.scan

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.opengl.GLSurfaceView
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import com.google.ar.core.ArCoreApk
import com.google.ar.core.Config
import com.google.ar.core.Session
import online.surveykit.scan.core.ExportFormat
import online.surveykit.scan.core.Exporter
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread
import kotlin.math.hypot

class MainActivity : Activity() {
    private lateinit var glView: GLSurfaceView
    private lateinit var renderer: ScanRenderer
    private lateinit var count: TextView
    private lateinit var hint: TextView
    private lateinit var diagnostics: TextView
    private lateinit var scanButton: Button
    private lateinit var viewButton: Button
    private lateinit var exportButton: Button
    private lateinit var newButton: Button

    private var session: Session? = null
    private var installRequested = false
    private var askedPermission = false
    private var exporting = false
    private var exported = true
    private var exportFile: File? = null
    private var pointCount = 0
    private var voxel = 1
    private var range = 1

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        exportFile = state?.getString("export")?.let(::File)

        glView = GLSurfaceView(this)
        @Suppress("DEPRECATION")
        renderer = ScanRenderer({ windowManager.defaultDisplay.rotation }) { s -> runOnUiThread { show(s) } }
        glView.preserveEGLContextOnPause = true
        glView.setEGLContextClientVersion(3)
        glView.setEGLConfigChooser(8, 8, 8, 8, 24, 0)
        glView.setRenderer(renderer)
        glView.setOnTouchListener(OrbitTouch())

        val root = FrameLayout(this)
        root.addView(glView)
        root.addView(controls())
        setContentView(root)
    }

    private fun controls(): View {
        val pad = dp(12)
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            setBackgroundColor(0xC80F1218.toInt())
        }
        fun text(size: Float) = TextView(this).apply { textSize = size; setTextColor(0xFFFFFFFF.toInt()); panel.addView(this) }
        count = text(18f)
        hint = text(14f)
        diagnostics = text(11f).apply { visibility = View.GONE }
        panel.setOnClickListener { diagnostics.visibility = if (diagnostics.visibility == View.GONE) View.VISIBLE else View.GONE }

        val row = LinearLayout(this)
        fun button(label: String, onClick: () -> Unit) = Button(this).apply {
            text = label
            isAllCaps = false
            setOnClickListener { onClick() }
            row.addView(this, LinearLayout.LayoutParams(0, dp(56), 1f))
        }
        scanButton = button("Skenovať") {
            renderer.scanning = !renderer.scanning
            if (renderer.scanning) { renderer.orbiting = false; exported = false }
            refresh()
        }
        viewButton = button("3D") {
            val on = !renderer.orbiting
            renderer.scanning = false
            glView.queueEvent { if (on) renderer.fitOrbit(); renderer.orbiting = on; runOnUiThread { refresh() } }
            refresh()
        }
        exportButton = button("Export") { chooseFormat() }
        newButton = button("Nový") { newScan() }

        return FrameLayout(this).apply {
            fitsSystemWindows = true
            addView(panel, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
            addView(row, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun show(s: ScanRenderer.Status) {
        pointCount = s.points
        count.text = String.format(Locale.forLanguageTag("sk"), "%,d bodov", s.points)
        if (!exporting) hint.text = s.hint
        diagnostics.text = s.diagnostics
        refresh()
    }

    private fun refresh() {
        scanButton.text = if (renderer.scanning) "Pauza" else "Skenovať"
        viewButton.text = if (renderer.orbiting) "Kamera" else "3D"
        scanButton.isEnabled = session != null && !exporting
        viewButton.isEnabled = pointCount > 0 && !exporting
        exportButton.isEnabled = pointCount > 0 && !exporting
        newButton.isEnabled = !exporting
    }

    private fun newScan() {
        fun spinner(items: List<String>, selected: Int) = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, items)
            setSelection(selected)
        }
        val v = spinner(VOXELS.map { it.first }, voxel)
        val r = spinner(RANGES.map { it.first }, range)
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(12), dp(24), 0)
            addView(TextView(context).apply { text = "Rozostup bodov" }); addView(v)
            addView(TextView(context).apply { text = "Dosah" }); addView(r)
        }
        AlertDialog.Builder(this).setTitle("Nový sken").setView(form)
            .apply { if (!exported && pointCount > 0) setMessage("Aktuálny sken ešte nie je exportovaný a zmaže sa.") }
            .setNegativeButton("Zrušiť", null)
            .setPositiveButton("Začať nový") { _, _ ->
                voxel = v.selectedItemPosition; range = r.selectedItemPosition
                exported = true
                renderer.maxRange = RANGES[range].second
                glView.queueEvent { renderer.newScan(VOXELS[voxel].second) }
            }.show()
    }

    private fun chooseFormat() {
        AlertDialog.Builder(this).setTitle("Formát").setItems(ExportFormat.entries.map { it.label }.toTypedArray()) { _, i ->
            export(ExportFormat.entries[i])
        }.show()
    }

    private fun export(format: ExportFormat) {
        exporting = true
        hint.text = "Exportujem"
        renderer.scanning = false
        refresh()
        // Queued behind the current frame: from then on nothing changes the cloud until the export ends.
        glView.queueEvent {
            val cloud = renderer.cloud
            thread {
                val result = runCatching {
                    val dir = File(cacheDir, "export").apply { deleteRecursively(); mkdirs() }
                    val name = "sken_" + SimpleDateFormat("yyyy-MM-dd_HHmm", Locale.US).format(Date())
                    File(dir, "$name.${format.extension}").also { f -> f.outputStream().buffered(1 shl 16).use { Exporter.write(cloud, format, it) } }
                }
                runOnUiThread {
                    exporting = false
                    refresh()
                    result.onSuccess(::offer).onFailure { toast("Export sa nepodaril: ${it.message}") }
                }
            }
        }
    }

    private fun offer(file: File) {
        if (isFinishing || isDestroyed) return
        exportFile = file
        AlertDialog.Builder(this).setTitle("${file.name} (${file.length() / 1_000_000} MB)")
            .setItems(arrayOf("Uložiť do telefónu", "Zdieľať")) { _, i -> if (i == 0) save(file) else share(file) }
            .show()
    }

    private fun save(file: File) {
        @Suppress("DEPRECATION")
        startActivityForResult(
            Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("application/octet-stream").putExtra(Intent.EXTRA_TITLE, file.name), SAVE
        )
    }

    private fun share(file: File) {
        val uri = FileProvider.getUriForFile(this, "$packageName.files", file)
        val send = Intent(Intent.ACTION_SEND).setType("application/octet-stream").putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        send.clipData = ClipData.newRawUri(file.name, uri)
        startActivity(Intent.createChooser(send, file.name))
        // Whether the other app really kept the file is unknown, so the scan still counts as unsaved.
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        val uri: Uri = data?.data ?: return
        val file = exportFile ?: return
        if (request != SAVE || result != RESULT_OK) return
        thread {
            val r = runCatching { contentResolver.openOutputStream(uri, "wt")!!.use { out -> file.inputStream().use { it.copyTo(out) } } }
            runOnUiThread {
                r.onSuccess { exported = true; toast("Uložené") }.onFailure { toast("Uloženie sa nepodarilo: ${it.message}") }
            }
        }
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        out.putString("export", exportFile?.path)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (exported || pointCount == 0) { @Suppress("DEPRECATION") return super.onBackPressed() }
        AlertDialog.Builder(this).setMessage("Sken nie je uložený. Zavrieť aplikáciu a zahodiť ho?")
            .setNegativeButton("Zostať", null).setPositiveButton("Zahodiť") { _, _ -> finish() }.show()
    }

    override fun onResume() {
        super.onResume()
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            if (!askedPermission) { askedPermission = true; requestPermissions(arrayOf(Manifest.permission.CAMERA), 1) } else noPermission()
        } else startAr()
        glView.onResume()
        refresh()
    }

    private fun noPermission() {
        count.text = "Chýba povolenie kamery"
        hint.text = "Ťukni sem a povoľ kameru v nastaveniach aplikácie."
        hint.setOnClickListener { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))) }
    }

    private fun startAr() {
        hint.setOnClickListener(null)
        hint.isClickable = false
        try {
            if (session == null) {
                if (ArCoreApk.getInstance().requestInstall(this, !installRequested) == ArCoreApk.InstallStatus.INSTALL_REQUESTED) {
                    installRequested = true
                    return
                }
                val s = Session(this)
                if (!s.isDepthModeSupported(Config.DepthMode.RAW_DEPTH_ONLY)) {
                    s.close()
                    count.text = "Telefón nepodporuje ARCore Depth API"
                    return
                }
                s.configure(Config(s).apply {
                    depthMode = Config.DepthMode.RAW_DEPTH_ONLY
                    focusMode = Config.FocusMode.AUTO
                    planeFindingMode = Config.PlaneFindingMode.DISABLED
                    lightEstimationMode = Config.LightEstimationMode.DISABLED
                    updateMode = Config.UpdateMode.LATEST_CAMERA_IMAGE
                })
                session = s
            }
            session!!.resume()
            renderer.session = session
        } catch (e: Exception) {
            count.text = "AR sa nepodarilo spustiť"
            hint.text = "${e.javaClass.simpleName}: ${e.message ?: "skús aktualizovať Google Play Services for AR"}"
        }
    }

    override fun onPause() {
        super.onPause()
        // Stop the GL thread first, it must not call update() on a paused session.
        glView.onPause()
        renderer.session = null
        renderer.scanning = false
        session?.pause()
    }

    override fun onDestroy() {
        super.onDestroy()
        session?.close()
        session = null
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    private inner class OrbitTouch : View.OnTouchListener {
        private var n = 0
        private var x = 0f
        private var y = 0f
        private var gap = 0f

        override fun onTouch(v: View, e: MotionEvent): Boolean {
            if (!renderer.orbiting) return false
            val lifted = if (e.actionMasked == MotionEvent.ACTION_POINTER_UP) e.actionIndex else -1
            val ids = (0 until e.pointerCount).filter { it != lifted }.take(2)
            val cx = ids.map { e.getX(it) }.average().toFloat()
            val cy = ids.map { e.getY(it) }.average().toFloat()
            val g = if (ids.size == 2) hypot(e.getX(ids[0]) - e.getX(ids[1]), e.getY(ids[0]) - e.getY(ids[1])) else 0f
            if (e.actionMasked == MotionEvent.ACTION_MOVE && ids.size == n) {
                if (n == 1) renderer.orbit.rotate(cx - x, cy - y)
                else {
                    renderer.orbit.pan((cx - x) / v.height, (cy - y) / v.height)
                    if (gap > 0 && g > 0) renderer.orbit.zoom(g / gap)
                }
            }
            n = ids.size; x = cx; y = cy; gap = g
            return true
        }
    }

    private companion object {
        const val SAVE = 2
        val VOXELS = listOf("5 mm" to 0.005f, "1 cm" to 0.01f, "2 cm" to 0.02f, "5 cm" to 0.05f)
        val RANGES = listOf("2 m" to 2f, "4 m" to 4f, "6 m" to 6f)
    }
}
