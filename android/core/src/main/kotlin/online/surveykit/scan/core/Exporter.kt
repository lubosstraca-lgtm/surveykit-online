package online.surveykit.scan.core

import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Calendar
import java.util.Locale
import kotlin.math.roundToInt

enum class ExportFormat(val extension: String, val label: String) {
    LAS("las", "LAS 1.2"),
    PLY("ply", "PLY"),
    XYZ("xyz", "XYZ (text)"),
}

/**
 * Writes confirmed points in metres, Z up: X = right, Y = forward, Z = height,
 * relative to where the scan started (AR world space is Y up). LAS intensity holds the confidence.
 */
object Exporter {
    fun write(cloud: CloudView, region: Region?, format: ExportFormat, out: OutputStream) {
        when (format) {
            ExportFormat.LAS -> las(cloud, region, out)
            ExportFormat.PLY -> ply(cloud, region, out)
            ExportFormat.XYZ -> xyz(cloud, region, out)
        }
        out.flush()
    }

    private inline fun CloudView.zUp(region: Region?, f: (x: Float, y: Float, z: Float, i: Int) -> Unit) =
        forEach(region) { i, x, y, z -> f(x, -z, y, i) }

    private fun count(c: CloudView, region: Region?): Int {
        var n = 0
        c.forEach(region) { _, _, _, _ -> n++ }
        return n
    }

    private fun xyz(c: CloudView, region: Region?, out: OutputStream) {
        val w = out.bufferedWriter(Charsets.US_ASCII)
        c.zUp(region) { x, y, z, i ->
            // Locale.US: a Slovak locale would write decimal commas.
            w.write(String.format(Locale.US, "%.4f %.4f %.4f %d %d %d\n", x, y, z, c.r(i), c.g(i), c.b(i)))
        }
        w.flush()
    }

    private fun ply(c: CloudView, region: Region?, out: OutputStream) {
        out.write(
            ("ply\nformat binary_little_endian 1.0\nelement vertex ${count(c, region)}\n" +
                "property float x\nproperty float y\nproperty float z\n" +
                "property uchar red\nproperty uchar green\nproperty uchar blue\nend_header\n").toByteArray(Charsets.US_ASCII)
        )
        val b = le(15)
        c.zUp(region) { x, y, z, i ->
            b.clear()
            b.putFloat(x).putFloat(y).putFloat(z)
            b.put(c.r(i).toByte()).put(c.g(i).toByte()).put(c.b(i).toByte())
            out.write(b.array())
        }
    }

    private fun las(c: CloudView, region: Region?, out: OutputStream) {
        val lo = IntArray(3) { Int.MAX_VALUE }
        val hi = IntArray(3) { Int.MIN_VALUE }
        c.zUp(region) { x, y, z, _ ->
            val p = intArrayOf(q(x), q(y), q(z))
            for (k in 0..2) { lo[k] = minOf(lo[k], p[k]); hi[k] = maxOf(hi[k], p[k]) }
        }
        val total = count(c, region)
        if (total == 0) { lo.fill(0); hi.fill(0) }

        val cal = Calendar.getInstance()
        val h = le(LAS_HEADER)
        h.put("LASF".toByteArray(Charsets.US_ASCII))
        h.position(24); h.put(1).put(2)
        h.put("SurveyScan".toByteArray(Charsets.US_ASCII))
        h.position(58); h.put("SurveyScan Android".toByteArray(Charsets.US_ASCII))
        h.position(90)
        h.putShort(cal.get(Calendar.DAY_OF_YEAR).toShort()).putShort(cal.get(Calendar.YEAR).toShort())
        h.putShort(LAS_HEADER.toShort()).putInt(LAS_HEADER).putInt(0)
        h.put(2).putShort(LAS_RECORD.toShort())
        h.putInt(total)
        h.putInt(total); repeat(4) { h.putInt(0) } // points by return
        repeat(3) { h.putDouble(SCALE) }
        repeat(3) { h.putDouble(0.0) }
        for (k in 0..2) h.putDouble(hi[k] * SCALE).putDouble(lo[k] * SCALE)
        check(h.position() == LAS_HEADER)
        out.write(h.array())

        val b = le(LAS_RECORD)
        c.zUp(region) { x, y, z, i ->
            b.clear()
            b.putInt(q(x)).putInt(q(y)).putInt(q(z))
            b.putShort((c.confidence(i) * 257).toShort()).put(0x09).put(0).put(0).put(0).putShort(0) // return 1 of 1
            b.putShort((c.r(i) * 257).toShort()).putShort((c.g(i) * 257).toShort()).putShort((c.b(i) * 257).toShort())
            out.write(b.array())
        }
    }

    private const val LAS_HEADER = 227
    private const val LAS_RECORD = 26
    private const val SCALE = 0.0001
    private fun q(v: Float) = (v / SCALE).roundToInt()
    private fun le(n: Int): ByteBuffer = ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN)
}
