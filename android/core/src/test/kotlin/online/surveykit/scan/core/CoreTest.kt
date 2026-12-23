package online.surveykit.scan.core

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

class CoreTest {
    private fun VoxelCloud.see(x: Float, y: Float, z: Float, times: Int = 3) =
        repeat(times) { add(it, x, y, z, 10, 20, 30, 1f) }

    @Test fun mergesWithinVoxelAndCountsFramesOnce() {
        val c = VoxelCloud(0.01f)
        repeat(10) { c.add(1, 0.001f, 0f, 0f, 0, 0, 0, 1f) }
        assertEquals(1, c.size)
        assertEquals(0, c.confirmed)
        c.add(2, 0.003f, 0f, 0f, 0, 0, 0, 10f)
        c.add(3, 0.002f, 0f, 0f, 0, 0, 0, 1f)
        assertEquals(1, c.confirmed)
        assertEquals(0.002f, c.x(0), 1e-4f)
        c.add(4, -0.001f, 0f, 0f, 0, 0, 0, 1f) // other side of zero is another voxel
        assertEquals(2, c.size)
    }

    @Test fun survivesGrowthAndStopsAtLimit() {
        val c = VoxelCloud(0.01f, maxPoints = 200_000)
        repeat(3) { f -> for (i in 0 until 250_000) c.add(f, (i % 500) * 0.01f + 0.005f, (i / 500) * 0.01f + 0.005f, -1f, 1, 2, 3, 1f) }
        assertEquals(200_000, c.size)
        assertEquals(200_000, c.confirmed)
        assertTrue(c.isFull)
    }

    private val w = 8
    private val h = 6

    private fun plane(size: Int, px: Int, row: Int, fill: (Int) -> Byte) =
        Plane(ByteBuffer.allocateDirect(size).order(ByteOrder.LITTLE_ENDIAN).also { for (i in 0 until size) it.put(i, fill(i)) }, row, px)

    private fun depthFrame(mm: (Int, Int) -> Int, conf: Int = 255): DepthFrame {
        val row = w * 2 + 4 // padded rows
        val d = ByteBuffer.allocateDirect(row * h).order(ByteOrder.LITTLE_ENDIAN)
        for (y in 0 until h) for (x in 0 until w) d.putShort(y * row + x * 2, mm(x, y).toShort())
        return DepthFrame(w, h, Plane(d, row, 2), plane(w * h, 1, w) { conf.toByte() }, 10f, 10f, 4f, 3f)
    }

    // Left half dark, right half bright, neutral chroma.
    private val color = ColorFrame(
        16, 12, plane(16 * 12, 1, 16) { if (it % 16 < 8) 50 else 200.toByte() },
        plane(8 * 6 * 2, 2, 16) { 128.toByte() }, plane(8 * 6 * 2, 2, 16) { 128.toByte() },
        floatArrayOf(0f, 0f, 16f, 0f, 0f, 12f),
    )
    private val identity = FloatArray(16).also { for (i in 0..3) it[i * 5] = 1f }

    @Test fun projectsPlaneInFrontOfCamera() {
        val c = VoxelCloud(0.001f)
        DepthProjector.integrate(c, 1, depthFrame({ _, _ -> 2000 }), color, identity, 128, 0.2f, 5f)
        assertEquals((w - 1) * (h - 1), c.size)
        assertEquals((0.5f - 4) * 2 / 10, c.x(0), 1e-5f)
        assertEquals((3 - 0.5f) * 2 / 10, c.y(0), 1e-5f) // top row is up
        assertEquals(-2f, c.z(0), 1e-5f)
        assertEquals(50, c.r(0))
        assertEquals(200, c.r(w - 2))
    }

    @Test fun appliesPose() {
        // 90 deg about Y (camera -Z looks along world -X), moved to (1, 2, 3).
        val p = floatArrayOf(0f, 0f, -1f, 0f, 0f, 1f, 0f, 0f, 1f, 0f, 0f, 0f, 1f, 2f, 3f, 1f)
        val c = VoxelCloud(0.001f)
        DepthProjector.integrate(c, 1, depthFrame({ _, _ -> 2000 }), color, p, 128, 0.2f, 5f)
        for (i in 0 until c.size) assertEquals(-1f, c.x(i), 1e-5f)
    }

    @Test fun rejectsBadPixels() {
        fun count(f: DepthFrame) = VoxelCloud(0.001f).also { DepthProjector.integrate(it, 1, f, color, identity, 128, 0.2f, 5f) }.size
        assertEquals(0, count(depthFrame({ _, _ -> 0 })))
        assertEquals(0, count(depthFrame({ _, _ -> 9000 })))
        assertEquals(0, count(depthFrame({ _, _ -> 40000 }))) // unsigned
        assertEquals(0, count(depthFrame({ _, _ -> 2000 }, conf = 100)))
        assertEquals((w - 2) * (h - 1), count(depthFrame({ x, _ -> if (x < 4) 1000 else 2000 }))) // one edge column gone
    }

    @Test fun exportsConfirmedPointsZUp() {
        val old = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("sk-SK"))
            val c = VoxelCloud(0.01f)
            c.see(1f, 2f, -3f); c.see(-1.5f, 0.25f, 4f); c.see(9f, 9f, 9f, times = 1)
            val text = ByteArrayOutputStream().also { Exporter.write(c.view(), null, ExportFormat.XYZ, it) }.toString()
            assertEquals("1.0000 3.0000 2.0000 10 20 30\n-1.5000 -4.0000 0.2500 10 20 30\n", text)
            // Kept in build/samples so they can be opened in other software.
            val dir = File("build/samples").apply { mkdirs() }
            for (f in ExportFormat.entries) File(dir, "t.${f.extension}").outputStream().use { Exporter.write(c.view(), null, f, it) }
            assertEquals(227L + 2 * 26, File(dir, "t.las").length())
        } finally { Locale.setDefault(old) }
    }
}
