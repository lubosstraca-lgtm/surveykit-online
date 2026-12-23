package online.surveykit.scan.core

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.io.FilterOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import java.util.zip.Inflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Photos taken during a scan together with the camera poses, for structure from motion and Gaussian splatting.
 * The index is a text file with one line per photo, so nothing is lost if the app dies.
 */
class PhotoSet(private val dir: File) {
    private val index = File(dir, "index.txt")

    val count get() = if (index.exists()) index.useLines { it.count() } else 0

    fun clear() { dir.deleteRecursively() }

    fun file(n: Int): File { dir.mkdirs(); return File(dir, String.format(Locale.US, "%05d.jpg", n)) }

    /**
     * Call when the photo is completely written. Poses are column-major, camera to cloud; camera looks along -Z, Y up.
     * [tracked] is the pose before it was aligned with the cloud, [time] in nanoseconds.
     */
    fun add(n: Int, width: Int, height: Int, fx: Float, fy: Float, cx: Float, cy: Float, pose: FloatArray, tracked: FloatArray, time: Long) {
        index.appendText((listOf(file(n).name, width, height, fx, fy, cx, cy) + pose.toList() + tracked.toList() + time).joinToString(" ") + "\n")
    }

    /** A zip in the Nerfstudio layout, in the same Z-up coordinates as the exported cloud, which goes along as the starting points. */
    class Photo(val file: File, val width: Int, val height: Int, val fx: Float, val fy: Float, val cx: Float, val cy: Float, val pose: FloatArray, val tracked: FloatArray, val time: Long)

    fun photos() = if (!index.exists()) emptyList() else index.readLines().map { it.split(' ') }.filter { it.size == 40 && File(dir, it[0]).exists() }.map { f ->
        fun m(from: Int) = FloatArray(16) { f[from + it].toFloat() }
        Photo(File(dir, f[0]), f[1].toInt(), f[2].toInt(), f[3].toFloat(), f[4].toFloat(), f[5].toFloat(), f[6].toFloat(), m(7), m(23), f[39].toLong())
    }

    /** A depth image kept for later, in one block of memory. */
    class Depth(val width: Int, val height: Int, val fx: Float, val fy: Float, val cx: Float, val cy: Float, val tracked: FloatArray, val time: Long, val data: ByteArray) {
        val depth get() = DepthFrame(width, height, Plane(ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN), width * 2, 2),
            Plane(ByteBuffer.wrap(data, width * height * 2, width * height).slice(), width, 1), fx, fy, cx, cy)
        val color get() = RgbFrame(width, height, data.copyOfRange(width * height * 3, data.size))

        companion object {
            /** Copies everything out of the camera's buffers. */
            fun of(d: DepthFrame, c: ColorSource, tracked: FloatArray, time: Long): Depth {
                val n = d.width * d.height
                val out = ByteBuffer.allocate(n * 6).order(ByteOrder.LITTLE_ENDIAN)
                val rgb = IntArray(3)
                for (y in 0 until d.height) for (x in 0 until d.width) {
                    val i = y * d.width + x
                    out.putShort(i * 2, d.depth.data.getShort(y * d.depth.rowStride + x * d.depth.pixelStride))
                    out.put(n * 2 + i, d.confidence.data.get(y * d.confidence.rowStride + x * d.confidence.pixelStride))
                    c.sample((x + 0.5f) / d.width, (y + 0.5f) / d.height, rgb)
                    for (k in 0..2) out.put(n * 3 + i * 3 + k, rgb[k].toByte())
                }
                return Depth(d.width, d.height, d.fx, d.fy, d.cx, d.cy, tracked, time, out.array())
            }
        }
    }

    private val depths = File(dir, "depth.bin")

    /** Each image is written on its own, so nothing is lost if the app dies. */
    fun addDepth(d: Depth) {
        dir.mkdirs()
        val packed = ByteArrayOutputStream()
        val deflater = Deflater(Deflater.BEST_SPEED)
        DeflaterOutputStream(packed, deflater).use { it.write(d.data) }
        deflater.end()
        val block = ByteArrayOutputStream()
        DataOutputStream(block).apply {
            writeInt(d.width); writeInt(d.height)
            for (v in listOf(d.fx, d.fy, d.cx, d.cy) + d.tracked.toList()) writeFloat(v)
            writeLong(d.time); writeInt(packed.size()); packed.writeTo(this)
        }
        FileOutputStream(depths, true).use { block.writeTo(it) }
    }

    fun forEachDepth(f: (Depth) -> Unit) {
        if (!depths.exists()) return
        DataInputStream(depths.inputStream().buffered(1 shl 16)).use { s ->
            while (true) {
                val d = try {
                    val w = s.readInt(); val h = s.readInt()
                    val k = FloatArray(20) { s.readFloat() }
                    val time = s.readLong()
                    val packed = ByteArray(s.readInt()).also { s.readFully(it) }
                    val data = ByteArray(w * h * 6)
                    val inflater = Inflater().apply { setInput(packed) }
                    var n = 0
                    while (n < data.size) { val got = inflater.inflate(data, n, data.size - n); if (got <= 0) break; n += got }
                    inflater.end()
                    Depth(w, h, k[0], k[1], k[2], k[3], k.copyOfRange(4, 20), time, data)
                } catch (e: EOFException) { return }
                f(d)
            }
        }
    }

    fun export(cloud: CloudView, out: OutputStream) {
        val frames = index.readLines().map { it.split(' ') }.filter { it.size >= 23 && File(dir, it[0]).exists() }
        val zip = ZipOutputStream(out)
        zip.setLevel(Deflater.BEST_SPEED)
        zip.putNextEntry(ZipEntry("transforms.json"))
        zip.write(json(frames).toByteArray())
        zip.closeEntry()
        zip.putNextEntry(ZipEntry("points.ply"))
        val entry = object : FilterOutputStream(zip) {
            override fun write(b: ByteArray, off: Int, len: Int) = zip.write(b, off, len)
            override fun close() = Unit
        }.buffered(1 shl 16)
        Exporter.write(cloud, null, ExportFormat.PLY, entry)
        entry.flush()
        zip.closeEntry()
        for (f in frames) {
            zip.putNextEntry(ZipEntry("images/${f[0]}"))
            File(dir, f[0]).inputStream().use { it.copyTo(zip) }
            zip.closeEntry()
        }
        zip.finish()
    }

    private fun json(frames: List<List<String>>) = buildString {
        append("{\n\"camera_model\": \"OPENCV\",\n\"ply_file_path\": \"points.ply\",\n\"frames\": [\n")
        frames.forEachIndexed { i, f ->
            val p = f.subList(7, 23)
            // Rows of the matrix; cloud (x, y, z) becomes (x, -z, y).
            fun row(r: Int, sign: String = "") = (0..3).joinToString(", ", "[", "]") { c -> p[c * 4 + r].let { if (sign.isEmpty()) it else (-it.toFloat()).toString() } }
            append("{\"file_path\": \"images/${f[0]}\", \"w\": ${f[1]}, \"h\": ${f[2]}, \"fl_x\": ${f[3]}, \"fl_y\": ${f[4]}, \"cx\": ${f[5]}, \"cy\": ${f[6]}, ")
            append("\"transform_matrix\": [${row(0)}, ${row(2, "-")}, ${row(1)}, [0, 0, 0, 1]]}")
            append(if (i < frames.size - 1) ",\n" else "\n")
        }
        append("]\n}\n")
    }
}
