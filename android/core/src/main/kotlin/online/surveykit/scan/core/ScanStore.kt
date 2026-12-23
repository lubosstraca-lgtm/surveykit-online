package online.surveykit.scan.core

import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Keeps the scan in progress on disk. A crash while saving leaves the previous version intact. */
class ScanStore(private val file: File) {
    val exists get() = file.exists()

    fun delete() { file.delete() }

    fun save(c: CloudView) {
        val tmp = File(file.path + ".tmp")
        RandomAccessFile(tmp, "rw").use { f ->
            f.setLength(0)
            val b = ByteBuffer.allocate(RECORD * BLOCK).order(ByteOrder.LITTLE_ENDIAN)
            b.putInt(MAGIC).putInt(VERSION).putFloat(c.voxelSize).putInt(c.size)
            for (i in 0 until c.size) {
                if (b.remaining() < RECORD) { f.write(b.array(), 0, b.position()); b.clear() }
                b.putLong(c.keys[i]).putFloat(c.x(i)).putFloat(c.y(i)).putFloat(c.z(i)).putFloat(c.weight[i])
                b.put(c.r(i).toByte()).put(c.g(i).toByte()).put(c.b(i).toByte()).put(c.hits[i]).put(c.confidence(i).toByte())
            }
            f.write(b.array(), 0, b.position())
            f.fd.sync()
        }
        if (!tmp.renameTo(file)) throw IOException("rename failed")
    }

    fun load(): CloudView = DataInputStream(file.inputStream()).use { s ->
        val head = ByteBuffer.wrap(ByteArray(16).also(s::readFully)).order(ByteOrder.LITTLE_ENDIAN)
        val magic = head.getInt()
        val version = head.getInt()
        if (magic != MAGIC || version !in 1..VERSION) throw IOException("unknown format")
        val record = if (version == 1) RECORD - 1 else RECORD // version 1 had no confidence
        val voxel = head.getFloat()
        val n = head.getInt()
        if (n < 0 || file.length() != 16L + n.toLong() * record) throw IOException("damaged file")
        val c = CloudView(voxel, n, LongArray(n), FloatArray(n * 3), FloatArray(n * 3), FloatArray(n), ByteArray(n), FloatArray(n))
        val bytes = ByteArray(RECORD * BLOCK)
        var i = 0
        while (i < n) {
            val count = minOf(BLOCK, n - i)
            s.readFully(bytes, 0, count * record)
            val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            repeat(count) {
                c.keys[i] = b.getLong()
                for (k in 0..2) c.xyz[i * 3 + k] = b.getFloat()
                c.weight[i] = b.getFloat()
                for (k in 0..2) c.rgb[i * 3 + k] = (b.get().toInt() and 0xFF).toFloat()
                c.hits[i] = b.get()
                if (version > 1) c.conf[i] = (b.get().toInt() and 0xFF).toFloat()
                i++
            }
        }
        c
    }

    private companion object {
        const val MAGIC = 0x4E435353 // "SSCN"
        const val VERSION = 2
        const val RECORD = 29
        const val BLOCK = 8192
    }
}
