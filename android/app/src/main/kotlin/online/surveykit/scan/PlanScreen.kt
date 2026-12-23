package online.surveykit.scan

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.Context
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import online.surveykit.scan.core.FloorPlan
import online.surveykit.scan.core.Region
import online.surveykit.scan.core.Volume
import java.util.Locale
import kotlin.math.hypot

/** Large floor plan with measuring, a height slice, and an area used for cropping and volume. */
@SuppressLint("ViewConstructor")
class PlanScreen(context: Context, private val host: Host) : LinearLayout(context) {
    interface Host {
        /** The slice changed, the plan has to be built again. */
        fun planChanged()
        fun cropChanged(region: Region?)
        fun computeVolume(region: Region, tilted: Boolean, done: (Volume.Result?) -> Unit)
        fun exportPlan()
        fun closePlan()
    }

    private enum class Tool { MEASURE, AREA, SLICE }

    val map = MapView(context, interactive = true)
    var plan: FloorPlan? = null
        private set
    val slice: ClosedFloatingPointRange<Float>?
        get() = if (tool == Tool.SLICE) height(sliceBar).let { it - SLICE / 2..it + SLICE / 2 } else null
    val region: Region?
        get() {
            if (outline.size < 3) return null
            val a = if (fromBar.progress == 0) Float.NEGATIVE_INFINITY else height(fromBar)
            val b = if (toBar.progress == STEPS) Float.POSITIVE_INFINITY else height(toBar)
            return Region(FloatArray(outline.size) { outline[it][0] }, FloatArray(outline.size) { outline[it][1] }, minOf(a, b), maxOf(a, b))
        }

    var look = MapView.Look.REAL
        private set
    private var tool = Tool.MEASURE
    private val outline = ArrayList<FloatArray>()
    private val measured = ArrayList<FloatArray>()
    private val dp = resources.displayMetrics.density
    private val info = text(15f)
    private val tools = LinkedHashMap<Tool, Button>()
    private val areaPanel = column()
    private val slicePanel = column()
    private val sliceBar = SeekBar(context)
    private val fromBar = SeekBar(context)
    private val toBar = SeekBar(context)
    private val fromLabel = text(13f)
    private val toLabel = text(13f)
    private val cropBox = CheckBox(context)
    private lateinit var volumeButton: Button

    init {
        orientation = VERTICAL
        setBackgroundColor(0xFF0F1218.toInt())
        isClickable = true // touches must not reach the camera view below
        info.minLines = 2
        addView(info)
        addView(map, LayoutParams(-1, 0, 1f))

        for (bar in listOf(sliceBar, fromBar, toBar)) bar.max = STEPS
        toBar.progress = STEPS
        sliceBar.progress = STEPS * 2 / 5

        slicePanel.addView(sliceBar)
        areaPanel.addView(fromLabel); areaPanel.addView(fromBar)
        areaPanel.addView(toLabel); areaPanel.addView(toBar)
        cropBox.text = "Orezať 3D a export na oblasť"
        cropBox.setTextColor(WHITE)
        areaPanel.addView(cropBox)
        areaPanel.addView(row().apply {
            button("Späť o bod") { outline.removeLastOrNull(); areaChanged() }
            button("Zmazať") { outline.clear(); areaChanged() }
            volumeButton = button("Objem") { askVolume() }
        })
        addView(slicePanel); addView(areaPanel)
        addView(row().apply {
            tools[Tool.MEASURE] = button("Merať") { select(Tool.MEASURE) }
            tools[Tool.AREA] = button("Oblasť") { select(Tool.AREA) }
            tools[Tool.SLICE] = button("Rez") { select(Tool.SLICE) }
        })
        addView(row().apply {
            button("Farby") { look = MapView.Look.entries[(look.ordinal + 1) % MapView.Look.entries.size]; showInfo(); host.planChanged() }
            button("Celý plán") { map.fit() }
            button("Export") { host.exportPlan() }
            button("Zavrieť") { host.closePlan() }
        })

        sliceBar.onChange { showInfo(); host.planChanged() }
        fromBar.onChange { areaChanged() }
        toBar.onChange { areaChanged() }
        cropBox.setOnCheckedChangeListener { _, _ -> cropChanged() }
        map.onTapPlan = ::tapped
        map.outline = outline
        map.measured = measured
        select(Tool.MEASURE)
    }

    fun reset() {
        outline.clear(); measured.clear()
        fromBar.progress = 0; toBar.progress = STEPS
        cropBox.isChecked = false
        plan = null
        map.setPlan(null, null)
        map.fit()
        areaChanged()
    }

    fun show(p: FloorPlan?, image: android.graphics.Bitmap?) {
        plan = p
        map.setPlan(p, image)
        showInfo()
    }

    private fun select(t: Tool) {
        val sliced = tool == Tool.SLICE
        tool = t
        for ((k, b) in tools) b.setTextColor(if (k == t) 0xFFF99202.toInt() else WHITE)
        areaPanel.visibility = if (t == Tool.AREA) View.VISIBLE else View.GONE
        slicePanel.visibility = if (t == Tool.SLICE) View.VISIBLE else View.GONE
        showInfo()
        if (sliced != (t == Tool.SLICE)) host.planChanged()
    }

    private fun tapped(x: Float, z: Float) {
        when (tool) {
            Tool.AREA -> { outline.add(floatArrayOf(x, z)); areaChanged() }
            else -> {
                if (measured.size == 2) measured.clear()
                measured.add(floatArrayOf(x, z))
                showInfo()
                map.invalidate()
            }
        }
    }

    private fun areaChanged() { showInfo(); map.invalidate(); cropChanged() }

    private fun cropChanged() = host.cropChanged(if (cropBox.isChecked) region?.takeIf { it.isSimple } else null)

    private fun showInfo() {
        val r = region
        val distance = if (measured.size == 2) "Vzdialenosť ${metres(hypot(measured[1][0] - measured[0][0], measured[1][1] - measured[0][1]))}" else null
        val base = plan?.minY ?: 0f
        info.text = when (tool) {
            Tool.MEASURE -> distance ?: if (measured.size == 1) "Ťukni na druhý bod" else "Ťukni na dva body a odmeriam ich\n${look.label}"
            Tool.SLICE -> "Rez ${metres(height(sliceBar) - base)} nad najnižším bodom" + if (distance != null) "\n$distance" else ""
            Tool.AREA -> when {
                r == null -> "Ťukaním obkresli oblasť, aspoň tri body"
                !r.isSimple -> "Obrys oblasti sa kríži. Vráť sa o bod."
                else -> String.format(SK, "Plocha %.2f m²", r.area)
            }
        }
        fromLabel.text = "Výška od: " + if (fromBar.progress == 0) "bez obmedzenia" else metres(height(fromBar) - base)
        toLabel.text = "Výška do: " + if (toBar.progress == STEPS) "bez obmedzenia" else metres(height(toBar) - base)
        volumeButton.isEnabled = r != null && r.isSimple
    }

    private fun askVolume() {
        AlertDialog.Builder(context).setTitle("Objem voči rovine")
            .setItems(arrayOf("Šikmá rovina podľa okraja oblasti", "Vodorovná rovina v priemernej výške okraja")) { _, i ->
                val r = region ?: return@setItems
                info.text = "Počítam objem"
                host.computeVolume(r, tilted = i == 0) { v -> showInfo(); showVolume(v) }
            }.show()
    }

    private fun showVolume(v: Volume.Result?) {
        val text = if (v == null) "Na okraji oblasti je málo bodov, rovinu z nich neurčím. Obkresli oblasť po naskenovanom teréne okolo hromady alebo výkopu."
        else String.format(
            SK, "Nad rovinou: %.3f m³\nPod rovinou: %.3f m³\nRozdiel: %+.3f m³\n\nPlocha: %.2f m²\nNaskenované: %.0f %% plochy, zvyšok je doplnený z okolia\nOkraj sedí na rovinu na ±%.1f cm",
            v.above, v.below, v.above - v.below, v.area, v.scanned * 100, v.edgeError * 100,
        )
        AlertDialog.Builder(context).setTitle("Objem").setMessage(text).setPositiveButton("Zavrieť", null).show()
    }

    private fun height(bar: SeekBar): Float {
        val p = plan ?: return 0f
        return p.minY + (p.maxY - p.minY) * bar.progress / STEPS
    }

    private fun SeekBar.onChange(f: () -> Unit) = setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(b: SeekBar, value: Int, user: Boolean) { if (user) f() }
        override fun onStartTrackingTouch(b: SeekBar) = Unit
        override fun onStopTrackingTouch(b: SeekBar) = Unit
    })

    private fun text(size: Float) = TextView(context).apply {
        textSize = size
        setTextColor(WHITE)
        setPadding((12 * dp).toInt(), (6 * dp).toInt(), (12 * dp).toInt(), (6 * dp).toInt())
    }
    private fun column() = LinearLayout(context).apply { orientation = VERTICAL }
    private fun row() = LinearLayout(context)
    private fun LinearLayout.button(label: String, onClick: () -> Unit) = Button(context).apply {
        text = label
        isAllCaps = false
        setOnClickListener { onClick() }
        this@button.addView(this, LayoutParams(0, (52 * dp).toInt(), 1f))
    }

    private companion object {
        const val STEPS = 1000
        const val SLICE = 0.1f
        const val WHITE = 0xFFFFFFFF.toInt()
        val SK: Locale = Locale.forLanguageTag("sk")
    }
}
