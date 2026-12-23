package online.surveykit.scan.core

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

class PhotoSetTest {
    @Test fun writesPackage() {
        val set = PhotoSet(File(Files.createTempDirectory("p").toFile(), "photos"))
        assertEquals(0, set.count)
        // 90 deg about Y, so the camera looks along cloud -X; standing at (1, 2, 3).
        val pose = floatArrayOf(0f, 0f, -1f, 0f, 0f, 1f, 0f, 0f, 1f, 0f, 0f, 0f, 1f, 2f, 3f, 1f)
        for (n in 0..1) { set.file(n).writeBytes(ByteArray(1000) { it.toByte() }); set.add(n, 1920, 1080, 1500f, 1500f, 960f, 540f, pose, pose, 5L + n) }
        val c = VoxelCloud(.01f); repeat(3) { c.add(it, -1f, 2.2f, 2.5f, 1, 2, 3, 1f) }
        File("build/samples").mkdirs(); File("build/samples/photos.zip").outputStream().use { set.export(c.view(), it) }
        val d = java.nio.ByteBuffer.allocateDirect(4 * 3 * 2).order(java.nio.ByteOrder.LITTLE_ENDIAN).apply { for (i in 0 until 12) putShort(i * 2, (i * 100).toShort()) }
        val k = java.nio.ByteBuffer.allocateDirect(12).apply { for (i in 0 until 12) put(i, (i * 20).toByte()) }
        for (t in 1L..2L) set.addDepth(PhotoSet.Depth.of(DepthFrame(4, 3, Plane(d, 8, 2), Plane(k, 4, 1), 1f, 2f, 3f, 4f), RgbFrame(1, 1, byteArrayOf(7, 8, -1)), pose, t))
        val back = ArrayList<PhotoSet.Depth>(); set.forEachDepth { back += it }
        assertEquals(listOf(1L, 2L), back.map { it.time }); assertArrayEquals(pose, back[1].tracked, 0f)
        assertEquals(1.1f, DepthProjector.reliableDepth(back[1].depth, 3, 2, 128), 1e-6f); assertEquals(0f, DepthProjector.reliableDepth(back[1].depth, 1, 0, 128), 0f)
        assertArrayEquals(intArrayOf(7, 8, 255), IntArray(3).also { back[1].color.sample(.9f, .9f, it) })
        assertEquals(6L, set.photos()[1].time)
        assertEquals(2, set.count); set.clear(); assertEquals(0, set.count)
    }
}
