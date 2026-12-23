package online.surveykit.scan.core

import java.io.File
import java.io.FilterOutputStream
import java.io.OutputStream
import java.util.Locale
import java.util.zip.Deflater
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

    /** Call when the photo is completely written. [pose] is column-major, camera to cloud; camera looks along -Z, Y up. */
    fun add(n: Int, width: Int, height: Int, fx: Float, fy: Float, cx: Float, cy: Float, pose: FloatArray) {
        index.appendText((listOf(file(n).name, width, height, fx, fy, cx, cy) + pose.toList()).joinToString(" ") + "\n")
    }

    /** A zip in the Nerfstudio layout, in the same Z-up coordinates as the exported cloud, which goes along as the starting points. */
    fun export(cloud: CloudView, out: OutputStream) {
        val frames = index.readLines().map { it.split(' ') }.filter { it.size == 23 && File(dir, it[0]).exists() }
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
            val p = f.drop(7)
            // Rows of the matrix; cloud (x, y, z) becomes (x, -z, y).
            fun row(r: Int, sign: String = "") = (0..3).joinToString(", ", "[", "]") { c -> p[c * 4 + r].let { if (sign.isEmpty()) it else (-it.toFloat()).toString() } }
            append("{\"file_path\": \"images/${f[0]}\", \"w\": ${f[1]}, \"h\": ${f[2]}, \"fl_x\": ${f[3]}, \"fl_y\": ${f[4]}, \"cx\": ${f[5]}, \"cy\": ${f[6]}, ")
            append("\"transform_matrix\": [${row(0)}, ${row(2, "-")}, ${row(1)}, [0, 0, 0, 1]]}")
            append(if (i < frames.size - 1) ",\n" else "\n")
        }
        append("]\n}\n")
    }
}
