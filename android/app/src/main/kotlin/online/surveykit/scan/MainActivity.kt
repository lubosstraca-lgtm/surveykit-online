package online.surveykit.scan

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.opengl.GLSurfaceView
import android.os.Bundle
import android.provider.Settings
import android.os.SystemClock
import android.text.format.Formatter
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import com.google.ar.core.ArCoreApk
import com.google.ar.core.CameraConfig
import com.google.ar.core.CameraConfigFilter
import com.google.ar.core.Config
import com.google.ar.core.Session
import online.surveykit.scan.core.ExportFormat
import online.surveykit.scan.core.Exporter
import online.surveykit.scan.core.FloorLeveler
import online.surveykit.scan.core.FloorPlan
import online.surveykit.scan.core.PhotoRefiner
import online.surveykit.scan.core.PhotoSet
import online.surveykit.scan.core.Region
import online.surveykit.scan.core.ScanStore
import online.surveykit.scan.core.Smoother
import online.surveykit.scan.core.Volume
import online.surveykit.scan.core.VoxelCloud
import org.opencv.android.OpenCVLoader
import java.io.File
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.EnumSet
import java.util.Locale
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.math.hypot
import kotlin.math.pow

class MainActivity : Activity(), PlanScreen.Host {
    private lateinit var glView: GLSurfaceView
    private lateinit var renderer: ScanRenderer
    private lateinit var photos: PhotoSet
    private lateinit var recorder: PhotoRecorder
    private lateinit var count: TextView
    private lateinit var hint: TextView
    private lateinit var diagnostics: TextView
    private lateinit var scanButton: Button
    private lateinit var viewButton: Button
    private lateinit var exportButton: Button
    private lateinit var newButton: Button
    private lateinit var miniMap: MapView
    private lateinit var lookPanel: LinearLayout
    private val colorButtons = ArrayList<Button>()
    private val smoothButtons = ArrayList<Button>()
    private var smoothing = 0
    private var leveled = false
    private var refined = false
    private var refinedCloud: VoxelCloud? = null
    private lateinit var refinedStore: ScanStore
    /** Set while the photos are being worked on. */
    private var refining: AtomicBoolean? = null
    private lateinit var refineButton: Button
    private lateinit var dualButton: Button
    private lateinit var levelButton: Button
    private lateinit var planScreen: PlanScreen

    private var session: Session? = null
    private var installRequested = false
    private var askedPermission = false
    private var exporting = false
    private var smoothingBusy = false
    private val busy get() = exporting || smoothingBusy
    private var exported = true
    private var exportFile: File? = null
    private var exportIsWholeScan = false
    private var pointCount = 0
    private var latest: ScanRenderer.Status? = null

    private val worker = Executors.newSingleThreadExecutor()
    private var planVersion = -1
    private var planTime = 0L
    private var planBusy = false

    private val saver = Executors.newSingleThreadExecutor()
    private lateinit var store: ScanStore
    private var savedVersion = 0
    private var nextSave = 0L
    private var saveBusy = false
    private var saveWarned = false
    private var paused = false
    private var loading = false
    private var voxel = 1
    private var range = 1
    private var align = true
    private var flatFloor = false

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        exportFile = state?.getString("export")?.let(::File)

        store = ScanStore(File(filesDir, "scan.bin"))
        refinedStore = ScanStore(File(filesDir, "refined.bin"))
        glView = GLSurfaceView(this)
        @Suppress("DEPRECATION")
        photos = PhotoSet(File(filesDir, "photos"))
        recorder = PhotoRecorder(photos).apply { enabled = true }
        renderer = ScanRenderer(recorder, { windowManager.defaultDisplay.rotation }) { s -> runOnUiThread { show(s) } }
        glView.preserveEGLContextOnPause = true
        glView.setEGLContextClientVersion(3)
        glView.setEGLConfigChooser(8, 8, 8, 8, 24, 0)
        glView.setRenderer(renderer)
        glView.setOnTouchListener(OrbitTouch())

        val root = FrameLayout(this)
        root.addView(glView)
        root.addView(controls())
        setContentView(root)
        loadSaved()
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
        dualButton = Button(this).apply {
            text = "Vyskúšať dve kamery naraz"
            isAllCaps = false
            visibility = View.GONE
            setOnClickListener { tryTwoCameras() }
            panel.addView(this)
        }
        panel.setOnClickListener { diagnostics.visibility = if (diagnostics.visibility == View.GONE) View.VISIBLE else View.GONE; dualButton.visibility = diagnostics.visibility }

        val row = LinearLayout(this)
        fun button(label: String, onClick: () -> Unit) = Button(this).apply {
            text = label
            isAllCaps = false
            textSize = 13f
            setPadding(0, 0, 0, 0)
            setOnClickListener { onClick() }
            row.addView(this, LinearLayout.LayoutParams(0, dp(56), 1f))
        }
        scanButton = button("Skenovať") {
            renderer.scanning = !renderer.scanning
            // More measurements are coming, so the result from the photos will be out of date.
            if (renderer.scanning) { smoothing = 0; leveled = false; dropRefined() }
            if (renderer.scanning) { renderer.orbiting = false; exported = false; smoothing = 0; leveled = false }
            refresh()
        }
        viewButton = button("3D") {
            val on = !renderer.orbiting
            renderer.scanning = false
            glView.queueEvent { if (on) renderer.fitOrbit(); renderer.orbiting = on; runOnUiThread { refresh() } }
            refresh()
        }
        button("Vzhľad") { lookPanel.visibility = if (lookPanel.visibility == View.GONE) View.VISIBLE else View.GONE }
        exportButton = button("Export") { chooseFormat() }
        newButton = button("Nový") { newScan() }

        lookPanel = lookPanel()
        miniMap = MapView(this, interactive = false).apply {
            contentDescription = "Pôdorys"
            visibility = View.GONE
            setOnClickListener { planScreen.visibility = View.VISIBLE; planScreen.map.fit(); planChanged() }
        }
        planScreen = PlanScreen(this, this).apply { visibility = View.GONE }

        return FrameLayout(this).apply {
            fitsSystemWindows = true
            addView(panel, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(miniMap, LinearLayout.LayoutParams(dp(140), dp(140)).apply { gravity = Gravity.END; setMargins(0, 0, dp(12), dp(12)) })
                addView(lookPanel)
                addView(row)
            }, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
            addView(planScreen, FrameLayout.LayoutParams(-1, -1))
        }
    }

    private fun lookPanel() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        visibility = View.GONE
        isClickable = true
        setBackgroundColor(0xC80F1218.toInt())
        setPadding(dp(12), dp(8), dp(12), dp(4))
        fun label(s: String) = addView(TextView(context).apply { text = s; setTextColor(0xFFFFFFFF.toInt()) })
        fun choices(into: ArrayList<Button>, names: List<String>, onPick: (Int) -> Unit) {
            val row = LinearLayout(context)
            names.forEachIndexed { i, name ->
                into.add(Button(context).apply {
                    text = name
                    isAllCaps = false
                    textSize = 13f
                    setPadding(0, 0, 0, 0)
                    setOnClickListener { onPick(i) }
                    row.addView(this, LinearLayout.LayoutParams(0, dp(48), 1f))
                })
            }
            addView(row)
        }
        label("Veľkosť bodov")
        addView(SeekBar(context).apply {
            max = 100
            progress = 40
            setPadding(paddingLeft, dp(8), paddingRight, dp(12))
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(b: SeekBar, value: Int, user: Boolean) { renderer.pointSize = 0.3f * 20f.pow(value / 100f) } // 0.3 to 6, middle about 1
                override fun onStartTrackingTouch(b: SeekBar) = Unit
                override fun onStopTrackingTouch(b: SeekBar) = Unit
            })
        })
        label("Farba (spoľahlivosť: červená nízka, zelená vysoká)")
        choices(colorButtons, listOf("Skutočná", "Spoľahlivosť")) { renderer.byConfidence = it == 1; refresh() }
        label("Vyhladenie a odstránenie šumu")
        choices(smoothButtons, SMOOTHING.map { it.first }) { process(it, leveled, refined) }
        val one = ArrayList<Button>()
        choices(one, listOf("Vyrovnať podlahu (len v interiéri)")) { process(smoothing, !leveled, refined) }
        levelButton = one[0]
        choices(one, listOf("Spresniť podľa fotiek")) { refining?.set(true) ?: process(smoothing, leveled, !refined) }
        refineButton = one[1]
    }

    /** Always starts from the measured points, so any level can be taken back. */
    private fun process(level: Int, floor: Boolean, photo: Boolean) {
        if (busy || loading || (level == smoothing && floor == leveled && photo == refined)) return
        val cancelled = AtomicBoolean()
        if (photo && refinedCloud == null && !refinedStore.exists) refining = cancelled
        renderer.scanning = false
        smoothingBusy = true
        hint.text = "Upravujem body, chvíľu to potrvá"
        refresh()
        glView.queueEvent {
            val raw = renderer.rawView()
            val version = renderer.rawVersion
            worker.execute {
                val result = runCatching {
                    val better = if (photo) refinedCloud ?: refine(raw.voxelSize, cancelled) else null
                    val base = better?.view() ?: raw
                    val smooth = if (level == 0) better else Smoother.smooth(base, SMOOTHING[level].second)
                    if (floor) FloorLeveler.level(smooth?.view() ?: base) ?: error("podlahu som v skene nenašiel") else smooth
                }
                runOnUiThread {
                    if (isDestroyed) return@runOnUiThread
                    refining = null
                    result.onFailure { smoothingBusy = false; refresh(); toast(if (it is CancellationException) "Zrušené" else if (it is OutOfMemoryError) "Telefónu nestačí pamäť" else "Úprava sa nepodarila: ${it.message}") }
                    result.onSuccess { cloud ->
                        glView.queueEvent {
                            val used = renderer.showSmoothed(cloud, version)
                            runOnUiThread { smoothingBusy = false; if (used) { smoothing = level; leveled = floor; refined = photo }; refresh() }
                        }
                    }
                }
            }
        }
    }

    private fun dropRefined() {
        refined = false
        refinedCloud = null
        saver.execute { refinedStore.delete() }
    }

    /** Worker thread. Takes the result of last time if there is one. */
    private fun refine(voxelSize: Float, cancelled: AtomicBoolean): VoxelCloud {
        if (refinedStore.exists) runCatching { VoxelCloud.restore(refinedStore.load(), 4_000_000) }.onSuccess { refinedCloud = it; return it }
        check(OpenCVLoader.initLocal()) { "knižnica OpenCV sa nenačítala" }
        val written = CountDownLatch(1)
        recorder.whenWritten { written.countDown() }
        written.await()
        val start = SystemClock.elapsedRealtime()
        val r = PhotoRefiner(photos, voxelSize, renderer.maxRange) { stage, done ->
            runOnUiThread { if (refining === cancelled) hint.text = "$stage, ${(done * 100).toInt()} %\nNechaj aplikáciu otvorenú" }
            !cancelled.get()
        }.run()
        refinedCloud = r.cloud
        saver.execute { runCatching { refinedStore.save(r.cloud.view()) } }
        val text = String.format(Locale.forLanguageTag("sk"), "Použité fotky: %d z %d\nSpoločné body: %,d, nezhoda %.2f px\nNajväčší posun telefónu: %.1f cm\nBody z fotiek: %,d z %,d\nTrvanie: %d s\n\n%s",
            r.photosUsed, r.photosTotal, r.spots, r.error, r.moved * 100, r.stereoPoints, r.cloud.confirmed, (SystemClock.elapsedRealtime() - start) / 1000, r.report)
        runOnUiThread { if (!isDestroyed) report("Spresnené podľa fotiek", text) }
        return r.cloud
    }

    private fun report(title: String, text: String) {
        AlertDialog.Builder(this).setTitle(title).setMessage(text).setPositiveButton("Zavrieť", null)
            .setNeutralButton("Zdieľať") { _, _ -> startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, "$title\n$text"), null)) }
            .show()
    }

    /** ARCore must not be measuring meanwhile; it may lose the camera. */
    private fun tryTwoCameras() {
        val s = session ?: return
        if (busy || loading) return
        renderer.scanning = false
        smoothingBusy = true
        hint.text = "Skúšam dve kamery, asi pol minúty"
        refresh()
        worker.execute {
            val text = runCatching {
                val test = DualCameraTest(this)
                test.besideArCore(s.cameraConfig.cameraId) { renderer.frames }
                val stopped = CountDownLatch(1)
                runOnUiThread { stopAr(); stopped.countDown() }
                stopped.await()
                Thread.sleep(500)
                test.alone()
                test.finish()
            }.getOrElse { "Test zlyhal: ${it.javaClass.simpleName}: ${it.message}" }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                smoothingBusy = false
                if (!paused) { startAr(); glView.onResume() }
                refresh()
                report("Dve kamery naraz", text)
            }
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun show(s: ScanRenderer.Status) {
        pointCount = s.points
        count.text = String.format(Locale.forLanguageTag("sk"), "%,d bodov", s.points)
        if (!busy) hint.text = s.hint
        diagnostics.text = s.diagnostics
        latest = s
        for (m in listOf(miniMap, planScreen.map)) { m.camera = s.camera; m.path = s.path; if (m.isShown) m.invalidate() }
        miniMap.visibility = if (s.points > 0) View.VISIBLE else View.GONE
        val now = SystemClock.elapsedRealtime()
        if (s.version != planVersion && now - planTime > 1000) updatePlan()
        if (s.rawVersion != savedVersion && now > nextSave) saveScan()
        refresh()
    }

    // ---- Floor plan ----

    private fun updatePlan() {
        val s = latest ?: return
        if (planBusy) return // the version check in show() brings us back
        planBusy = true
        planVersion = s.version
        val big = planScreen.visibility == View.VISIBLE
        val slice = planScreen.slice
        val look = planScreen.look
        worker.execute {
            val small = FloorPlan.build(s.cloud, null, 160)
            val smallImage = small?.let { MapView.image(it, look) }
            val large = if (big) FloorPlan.build(s.cloud, slice, 1000) else null
            val largeImage = large?.let { MapView.image(it, look) }
            runOnUiThread {
                planBusy = false
                planTime = SystemClock.elapsedRealtime()
                if (s.cloud.voxelSize != latest?.cloud?.voxelSize || latest?.points == 0) return@runOnUiThread // another scan by now
                miniMap.setPlan(small, smallImage)
                if (big) planScreen.show(large, largeImage)
            }
        }
    }

    override fun planChanged() { planVersion = -1; planTime = 0 }

    override fun cropChanged(region: Region?) {
        renderer.crop = region
        if (renderer.orbiting) glView.queueEvent { renderer.fitOrbit() }
    }

    override fun computeVolume(region: Region, tilted: Boolean, done: (Volume.Result?) -> Unit) {
        val cloud = latest?.cloud ?: return
        worker.execute { val v = Volume.compute(cloud, region, tilted); runOnUiThread { if (!isDestroyed) done(v) } }
    }

    override fun closePlan() { planScreen.visibility = View.GONE }

    override fun exportPlan() {
        val plan = planScreen.plan ?: return
        AlertDialog.Builder(this).setTitle("Pôdorys").setItems(arrayOf("Obrázok PNG", "Výkres DXF")) { _, i ->
            if (i == 0) {
                val image = Bitmap.createBitmap(planScreen.map.width, planScreen.map.height, Bitmap.Config.ARGB_8888)
                planScreen.map.draw(Canvas(image))
                writeFile("podorys", "png", false) { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
            } else {
                val region = planScreen.region
                writeFile("podorys", "dxf", false) { plan.writeDxf(region, it) }
            }
        }.show()
    }

    // ---- Continuous saving ----

    private fun saveScan() {
        val s = latest ?: return
        if (saveBusy || loading || s.rawVersion == savedVersion || s.raw.size == 0) return
        saveBusy = true
        val start = SystemClock.elapsedRealtime()
        saver.execute {
            val result = runCatching { store.save(s.raw) }
            runOnUiThread {
                saveBusy = false
                val now = SystemClock.elapsedRealtime()
                // Large scans take longer to write, so save them less often.
                nextSave = now + maxOf(15_000, (now - start) * 20)
                result.onSuccess {
                    savedVersion = s.rawVersion
                    if (paused) saveScan() // points that came after this save began
                }.onFailure {
                    if (!saveWarned) { saveWarned = true; toast("Priebežné ukladanie zlyhalo: ${it.message}") }
                }
            }
        }
    }

    private fun loadSaved() {
        if (!store.exists) {
            recorder.reset() // photos without a scan are of no use
            refinedStore.delete()
            return
        }
        loading = true
        recorder.loadCount()
        saver.execute {
            val result = runCatching { VoxelCloud.restore(store.load()) }
            runOnUiThread {
                result.onSuccess { cloud ->
                    glView.queueEvent {
                        renderer.restore(cloud)
                        runOnUiThread { loading = false; exported = false; refresh() }
                    }
                }.onFailure { loading = false; toast("Uložený sken sa nedá načítať: ${it.message}") }
                refresh()
            }
        }
    }

    // ---- Controls ----

    private fun refresh() {
        scanButton.text = if (renderer.scanning) "Pauza" else "Skenovať"
        viewButton.text = if (renderer.orbiting) "Kamera" else "3D"
        scanButton.isEnabled = session != null && !busy && !loading && !renderer.restored
        viewButton.isEnabled = pointCount > 0 && !busy
        exportButton.isEnabled = pointCount > 0 && !busy
        newButton.isEnabled = !busy && !loading
        fun mark(buttons: List<Button>, chosen: Int) = buttons.forEachIndexed { i, b -> b.setTextColor(if (i == chosen) 0xFFF99202.toInt() else 0xFFFFFFFF.toInt()) }
        mark(colorButtons, if (renderer.byConfidence) 1 else 0)
        mark(smoothButtons, smoothing)
        mark(listOf(levelButton), if (leveled) 0 else -1)
        dualButton.isEnabled = session != null && !busy && !loading
        mark(listOf(refineButton), if (refined) 0 else -1)
        refineButton.text = when {
            refining != null -> "Zrušiť spresňovanie"
            recorder.count == 0 -> "Spresniť podľa fotiek (sken nemá fotky)"
            else -> "Spresniť podľa fotiek (${recorder.count})"
        }
        refineButton.isEnabled = refining != null || (pointCount > 0 && recorder.count > 0 && !busy && !loading)
        for (b in smoothButtons + levelButton) b.isEnabled = pointCount > 0 && !busy && !loading
    }

    private fun newScan() {
        fun spinner(items: List<String>, selected: Int) = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, items)
            setSelection(selected)
        }
        val v = spinner(VOXELS.map { it.first }, voxel)
        val r = spinner(RANGES.map { it.first }, range)
        fun check(label: String, on: Boolean) = CheckBox(this).apply { text = label; isChecked = on }
        val a = check("Dorovnávať na už naskenované", align)
        val f = check("Rovná podlaha (len v interiéri)", flatFloor)
        val ph = check("Ukladať fotky (na spresnenie a splat)", recorder.enabled)
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(12), dp(24), 0)
            addView(TextView(context).apply { text = "Rozostup bodov" }); addView(v)
            addView(TextView(context).apply { text = "Dosah" }); addView(r)
            addView(a); addView(f); addView(ph)
        }
        AlertDialog.Builder(this).setTitle("Nový sken").setView(form)
            .apply { if (!exported && pointCount > 0) setMessage("Aktuálny sken ešte nie je exportovaný a zmaže sa.") }
            .setNegativeButton("Zrušiť", null)
            .setPositiveButton("Začať nový") { _, _ ->
                voxel = v.selectedItemPosition; range = r.selectedItemPosition
                align = a.isChecked; flatFloor = f.isChecked
                exported = true
                smoothing = 0; leveled = false
                recorder.enabled = ph.isChecked
                dropRefined()
                renderer.maxRange = RANGES[range].second
                planScreen.reset()
                miniMap.setPlan(null, null)
                glView.queueEvent {
                    recorder.reset()
                    renderer.newScan(VOXELS[voxel].second, align, flatFloor)
                    // Behind any save of the old scan that is still running.
                    runOnUiThread { nextSave = 0; saver.execute { store.delete() }; refresh() }
                }
            }.show()
    }

    private fun chooseFormat() {
        val what = (if (renderer.crop != null) "Export len vybranej oblasti" else "Export celého skenu") + (if (refined) ", spresnené" else "") + (if (smoothing > 0) ", vyhladené" else "") + if (leveled) ", vyrovnaná podlaha" else ""
        AlertDialog.Builder(this).setTitle(what).setItems((ExportFormat.entries.map { it.label } + if (recorder.count > 0) listOf("Fotky s polohami, ${recorder.count} ks (ZIP)") else emptyList()).toTypedArray()) { _, i ->
            if (i < ExportFormat.entries.size) export(ExportFormat.entries[i]) else exportPhotos()
        }.show()
    }

    private fun export(format: ExportFormat) {
        renderer.scanning = false
        val region = renderer.crop
        // Queued behind the current frame, so its points are included.
        glView.queueEvent {
            val cloud = renderer.shownView()
            runOnUiThread { writeFile("sken", format.extension, region == null) { Exporter.write(cloud, region, format, it) } }
        }
    }

    private fun exportPhotos() {
        renderer.scanning = false
        glView.queueEvent {
            val cloud = renderer.rawView()
            runOnUiThread { writeFile("fotky", "zip", false) { photos.export(cloud, it) } }
        }
    }

    private fun writeFile(prefix: String, extension: String, wholeScan: Boolean, write: (OutputStream) -> Unit) {
        if (exporting) return
        exporting = true
        hint.text = "Exportujem"
        refresh()
        thread {
            val result = runCatching {
                val dir = File(cacheDir, "export").apply { deleteRecursively(); mkdirs() }
                val name = prefix + SimpleDateFormat("_yyyy-MM-dd_HHmm", Locale.US).format(Date())
                File(dir, "$name.$extension").also { f -> f.outputStream().buffered(1 shl 16).use(write) }
            }
            runOnUiThread {
                exporting = false
                exportIsWholeScan = wholeScan
                refresh()
                result.onSuccess(::offer).onFailure { toast("Export sa nepodaril: ${it.message}") }
            }
        }
    }

    private fun offer(file: File) {
        if (isFinishing || isDestroyed) return
        exportFile = file
        AlertDialog.Builder(this).setTitle("${file.name} (${Formatter.formatShortFileSize(this, file.length())})")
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
                r.onSuccess { if (exportIsWholeScan) exported = true; toast("Uložené") }.onFailure { toast("Uloženie sa nepodarilo: ${it.message}") }
            }
        }
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        out.putString("export", exportFile?.path)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        // No warning needed when leaving: the scan is saved and opens again next time.
        @Suppress("DEPRECATION")
        if (planScreen.visibility == View.VISIBLE) closePlan() else super.onBackPressed()
    }

    override fun onResume() {
        super.onResume()
        paused = false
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
                // Photos need more than the default 640 x 480; everything else stays as ARCore prefers it.
                val usual = s.cameraConfig
                s.getSupportedCameraConfigs(CameraConfigFilter(s))
                    .filter { it.cameraId == usual.cameraId && it.fpsRange == usual.fpsRange && it.textureSize == usual.textureSize && it.depthSensorUsage == usual.depthSensorUsage && it.imageSize.width <= 1920 }
                    .maxByOrNull { it.imageSize.width * it.imageSize.height }?.let { s.cameraConfig = it }
                val stereo = CameraConfigFilter(s).setStereoCameraUsage(EnumSet.of(CameraConfig.StereoCameraUsage.REQUIRE_AND_USE))
                renderer.deviceInfo = ", dve kamery naraz: " + if (s.getSupportedCameraConfigs(stereo).isEmpty()) "nie" else "áno"
                session = s
            }
            session!!.resume()
            renderer.session = session
        } catch (e: Exception) {
            count.text = "AR sa nepodarilo spustiť"
            hint.text = "${e.javaClass.simpleName}: ${e.message ?: "skús aktualizovať Google Play Services for AR"}"
        }
    }

    private fun stopAr() {
        // Stop the GL thread first, it must not call update() on a paused session.
        glView.onPause()
        renderer.session = null
        renderer.scanning = false
        session?.pause()
    }

    override fun onPause() {
        super.onPause()
        stopAr()
        paused = true
        saveScan()
    }

    override fun onDestroy() {
        super.onDestroy()
        worker.shutdown()
        saver.shutdown() // still finishes a save in progress
        session?.close()
        session = null
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    private inner class OrbitTouch : View.OnTouchListener {
        private var n = 0
        private var x = 0f
        private var y = 0f
        private var gap = 0f
        private var downX = 0f
        private var downY = 0f
        private var tap = false

        override fun onTouch(v: View, e: MotionEvent): Boolean {
            if (!renderer.orbiting) return false
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { downX = e.x; downY = e.y; tap = true }
                MotionEvent.ACTION_POINTER_DOWN -> tap = false
                MotionEvent.ACTION_MOVE -> if (hypot(e.x - downX, e.y - downY) > dp(8)) tap = false
                MotionEvent.ACTION_UP -> if (tap && e.eventTime - e.downTime < 400) {
                    val px = e.x; val py = e.y
                    glView.queueEvent { renderer.measure(px, py, dp(20).toFloat()) }
                }
            }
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
        val SMOOTHING = listOf("Bez" to 0f, "Jemné" to 0.05f, "Stredné" to 0.1f, "Silné" to 0.15f)
        val RANGES = listOf("2 m" to 2f, "4 m" to 4f, "6 m" to 6f)
    }
}
