package online.surveykit.scan

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import online.surveykit.scan.core.FloorPlan
import java.util.Locale
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.floor
import kotlin.math.pow

fun metres(v: Float, signed: Boolean = false): String =
    String.format(Locale.forLanguageTag("sk"), if (signed) "%+.3f m" else "%.3f m", v)

/** Floor plan. The small one fits itself to the scan, the [interactive] one can be moved, zoomed and tapped. */
@SuppressLint("ViewConstructor")
class MapView(context: Context, private val interactive: Boolean) : View(context) {
    /** Position and (not normalized) direction in plan coordinates. */
    class Camera(val x: Float, val z: Float, val dx: Float, val dz: Float)

    var onTapPlan: ((x: Float, z: Float) -> Unit)? = null
    var camera: Camera? = null
    var path = FloatArray(0)
    var outline = listOf<FloatArray>()
    var measured = listOf<FloatArray>()

    private var plan: FloorPlan? = null
    private var bitmap: Bitmap? = null
    private var scale = 0f // pixels per metre, 0 = fit
    private var cx = 0f
    private var cz = 0f
    private val dp = resources.displayMetrics.density
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2 * dp; strokeJoin = Paint.Join.ROUND }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = WHITE; textSize = 13 * dp; setShadowLayer(4 * dp, 0f, 0f, BACKGROUND) }
    private val pixels = Paint() // no filtering, cells stay sharp
    private val matrix = Matrix()

    fun setPlan(p: FloorPlan?, image: Bitmap?) { plan = p; bitmap = image; invalidate() }

    fun fit() { scale = 0f; invalidate() }

    private fun fitNow(p: FloorPlan) {
        cx = p.minX + p.width * p.cell / 2
        cz = p.minZ + p.height * p.cell / 2
        scale = minOf(width / (p.width * p.cell), height / (p.height * p.cell), 400 * dp) * 0.88f
    }

    private fun sx(x: Float) = (x - cx) * scale + width / 2f
    private fun sy(z: Float) = (z - cz) * scale + height / 2f

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(BACKGROUND)
        val p = plan ?: return
        val image = bitmap ?: return
        val auto = scale == 0f
        if (auto) fitNow(p)

        matrix.setScale(p.cell * scale, p.cell * scale)
        matrix.postTranslate(sx(p.minX), sy(p.minZ))
        canvas.drawBitmap(image, matrix, pixels)

        if (path.size >= 4) {
            line.color = PATH
            for (i in 0 until path.size - 3 step 2) canvas.drawLine(sx(path[i]), sy(path[i + 1]), sx(path[i + 2]), sy(path[i + 3]), line)
        }
        drawOutline(canvas)
        if (measured.size == 2) {
            line.color = ORANGE
            canvas.drawLine(sx(measured[0][0]), sy(measured[0][1]), sx(measured[1][0]), sy(measured[1][1]), line)
        }
        fill.color = ORANGE
        for (m in measured) canvas.drawCircle(sx(m[0]), sy(m[1]), 5 * dp, fill)
        camera?.let { drawCamera(canvas, it) }
        if (interactive) drawScale(canvas)
        if (auto && !interactive) scale = 0f // keep following the scan
    }

    private fun drawOutline(canvas: Canvas) {
        if (outline.isEmpty()) return
        val shape = Path()
        outline.forEachIndexed { i, o -> if (i == 0) shape.moveTo(sx(o[0]), sy(o[1])) else shape.lineTo(sx(o[0]), sy(o[1])) }
        if (outline.size > 2) {
            shape.close()
            fill.color = 0x3300C853
            canvas.drawPath(shape, fill)
        }
        line.color = GREEN
        canvas.drawPath(shape, line)
        fill.color = GREEN
        if (interactive) for (o in outline) canvas.drawCircle(sx(o[0]), sy(o[1]), 5 * dp, fill)
    }

    private fun drawCamera(canvas: Canvas, c: Camera) {
        val len = hypot(c.dx, c.dz)
        val x = sx(c.x); val y = sy(c.z)
        fill.color = ORANGE
        if (len > 0.01f) {
            val dx = c.dx / len; val dy = c.dz / len
            canvas.drawPath(Path().apply {
                moveTo(x + dx * 14 * dp, y + dy * 14 * dp)
                lineTo(x - dy * 6 * dp, y + dx * 6 * dp)
                lineTo(x + dy * 6 * dp, y - dx * 6 * dp)
                close()
            }, fill)
        }
        canvas.drawCircle(x, y, 6 * dp, fill)
    }

    private fun drawScale(canvas: Canvas) {
        val max = 120 * dp / scale
        val unit = 10f.pow(floor(log10(max)))
        val m = unit * if (max / unit >= 5) 5 else if (max / unit >= 2) 2 else 1
        val x = 12 * dp; val y = height - 14 * dp
        line.color = WHITE
        canvas.drawLine(x, y, x + m * scale, y, line)
        for (end in listOf(x, x + m * scale)) canvas.drawLine(end, y - 4 * dp, end, y + 4 * dp, line)
        canvas.drawText(if (m >= 1) "${m.toInt()} m" else "${Math.round(m * 100)} cm", x, y - 8 * dp, label)
    }

    private val taps = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true
        override fun onSingleTapUp(e: MotionEvent): Boolean {
            if (scale > 0) onTapPlan?.invoke((e.x - width / 2f) / scale + cx, (e.y - height / 2f) / scale + cz)
            return true
        }
        override fun onScroll(first: MotionEvent?, e: MotionEvent, dx: Float, dy: Float): Boolean {
            if (scale > 0) { cx += dx / scale; cz += dy / scale; invalidate() }
            return true
        }
    })
    private val pinch = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean {
            if (scale == 0f) return false
            val fx = (d.focusX - width / 2f); val fy = (d.focusY - height / 2f)
            val new = (scale * d.scaleFactor).coerceIn(2f, 5000f)
            cx += fx / scale - fx / new
            cz += fy / scale - fy / new
            scale = new
            invalidate()
            return true
        }
    })

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (!interactive) return super.onTouchEvent(e)
        pinch.onTouchEvent(e)
        taps.onTouchEvent(e)
        return true
    }

    companion object {
        private const val WHITE = 0xFFFFFFFF.toInt()
        private const val ORANGE = 0xFFF99202.toInt()
        private const val GREEN = 0xFF00C853.toInt()
        private const val PATH = 0x99F99202.toInt()
        const val BACKGROUND = 0xE60F1218.toInt()

        fun image(p: FloorPlan, look: Look): Bitmap {
            val good = p.cells.indices.filter { p.cells[it] >= FloorPlan.SPARSE }
            // Indoor scans are dark; stretch them so that the brightest few percent reach full light.
            val light = good.map { maxOf(p.colors[it] shr 16 and 0xFF, p.colors[it] shr 8 and 0xFF, p.colors[it] and 0xFF) }.sorted()
            val gain = if (light.isEmpty()) 1f else (235f / light[(light.size * 0.96f).toInt()].coerceAtLeast(1)).coerceIn(1f, 3f)
            val heights = good.map { p.tops[it] }.sorted()
            val low = if (heights.isEmpty()) 0f else heights[(heights.size * 0.02f).toInt()]
            val high = if (heights.isEmpty()) 1f else maxOf(low + 0.1f, heights[(heights.size * 0.98f).toInt()])
            val hsv = floatArrayOf(0f, 0.75f, 0.95f)
            val c = IntArray(p.cells.size) { k ->
                when {
                    p.cells[k] == FloorPlan.EMPTY -> 0
                    p.cells[k] == FloorPlan.WEAK -> if (look == Look.DENSITY) 0xFFB3402E.toInt() else 0x66B3402E
                    look == Look.DENSITY -> if (p.cells[k] == FloorPlan.FULL) 0xFFDCE6F0.toInt() else 0xFFE8C547.toInt()
                    look == Look.HEIGHT -> {
                        hsv[0] = 240 * (1 - ((p.tops[k] - low) / (high - low)).coerceIn(0f, 1f)) // blue low, red high
                        Color.HSVToColor(hsv)
                    }
                    else -> {
                        val v = p.colors[k]
                        fun ch(shift: Int) = ((v shr shift and 0xFF) * gain).toInt().coerceIn(25, 255)
                        Color.rgb(ch(16), ch(8), ch(0))
                    }
                }
            }
            return Bitmap.createBitmap(c, p.width, p.height, Bitmap.Config.ARGB_8888)
        }
    }

    enum class Look(val label: String) { REAL("Skutočné farby"), HEIGHT("Výška: modrá nízko, červená vysoko"), DENSITY("Hustota: žltá málo bodov, červená nespoľahlivé") }
}
