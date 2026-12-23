package online.surveykit.scan.core

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Random
import kotlin.math.abs

class ToolsTest {
    private val all = Float.NEGATIVE_INFINITY to Float.POSITIVE_INFINITY
    private fun rect(x0: Float, z0: Float, x1: Float, z1: Float, y: Pair<Float, Float> = all) =
        Region(floatArrayOf(x0, x1, x1, x0), floatArrayOf(z0, z0, z1, z1), y.first, y.second)

    private fun surface(voxel: Float, half: Float, skip: (Float, Float) -> Boolean = { _, _ -> false }, h: (Float, Float) -> Float): VoxelCloud {
        val c = VoxelCloud(voxel); val rnd = Random(1); val n = (2 * half / voxel).toInt()
        repeat(3) { f -> for (a in 0 until n) for (b in 0 until n) {
            val x = -half + (a + 0.5f) * voxel; val z = -half + (b + 0.5f) * voxel
            if (!skip(x, z)) c.add(f, x, h(x, z) + (rnd.nextFloat() - 0.5f) * 0.004f, z, 1, 2, 3, 1f)
        } }
        return c
    }

    @Test fun regionHandlesConcaveShapes() {
        val l = Region(floatArrayOf(0f, 2f, 2f, 1f, 1f, 0f), floatArrayOf(0f, 0f, 1f, 1f, 2f, 2f), 0f, 1f)
        assertTrue(l.contains(0.5f, 0.5f, 1.5f)); assertFalse(l.contains(1.5f, 0.5f, 1.5f))
        assertFalse(l.contains(0.5f, 1.5f, 0.5f))
        assertTrue(l.isSimple); assertFalse(Region(floatArrayOf(0f, 1f, 1f, 0f), floatArrayOf(0f, 1f, 0f, 1f), 0f, 1f).isSimple)
        assertEquals(3f, l.area, 1e-5f)
        assertEquals(0.25f, l.distanceToEdge(0.25f, 1f), 1e-5f)
    }

    /** Pyramid with a 2 x 2 m base, 1 m high, on sloping ground: 4/3 m3. */
    private fun pile(x: Float, z: Float) = maxOf(0f, 1 - maxOf(abs(x), abs(z))) + 0.1f * x - 0.05f * z - 1.4f

    @Test fun volumeOfPileOnSlope() {
        val v = Volume.compute(surface(0.02f, 1.5f, h = ::pile).view(), rect(-1.3f, -1.3f, 1.3f, 1.3f), tilted = true)!!
        assertEquals(4f / 3, v.above, 0.03f); assertEquals(0f, v.below, 0.02f)
        assertEquals(2.6f * 2.6f, v.area, 1e-4f); assertTrue(v.scanned > 0.98f); assertTrue(v.edgeError < 0.005f)
    }

    @Test fun volumeOfPitWithHoleInScan() {
        // Box pit 1 x 1 x 0.5 m with a part of the bottom not scanned.
        val c = surface(0.02f, 1f, { x, z -> abs(x) < 0.15f && abs(z) < 0.15f }) { x, z -> if (abs(x) < 0.5f && abs(z) < 0.5f) -0.49f else 0.01f } // away from voxel borders
        val v = Volume.compute(c.view(), rect(-0.9f, -0.9f, 0.9f, 0.9f), tilted = false)!!
        assertEquals(0.5f, v.below, 0.03f); assertEquals(0f, v.above, 0.02f); assertEquals(1 - 0.09f / 3.24f, v.scanned, 0.01f)
        assertNull(Volume.compute(c.view(), rect(5f, 5f, 6f, 6f), true))
    }

    @Test fun planShowsDensityAndSlice() {
        val c = VoxelCloud(0.1f)
        repeat(3) { f -> for (a in 0 until 40) for (b in 0 until 40) if (a < 20 || (a + b) % 4 == 0) c.add(f, a * 0.1f + 0.05f, 0.05f, b * 0.1f + 0.05f, 0, 0, 0, 1f) }
        repeat(3) { f -> for (b in 0 until 40) c.add(f, 0.05f, 1.05f, b * 0.1f + 0.05f, 0, 0, 0, 1f) }
        val p = FloorPlan.build(c.view(), null, 11)!! // 0.4 m cells
        assertEquals(FloorPlan.FULL, p.cells[5 * p.width + 2]); assertEquals(FloorPlan.SPARSE, p.cells[5 * p.width + 8])
        val fine = FloorPlan.build(c.view(), null, 100)!!
        assertEquals(FloorPlan.FULL, fine.cells[20 * fine.width + 10]); assertEquals(FloorPlan.SPARSE, fine.cells[20 * fine.width + 32])
        val s = FloorPlan.build(c.view(), 1f..1.1f, 100)!!
        assertEquals(40, s.cells.count { it == FloorPlan.FULL })
        assertEquals(1.05f, fine.tops[20 * fine.width], 1e-3f); assertEquals(0.05f, fine.tops[20 * fine.width + 10], 1e-3f)
        assertTrue((0 until s.height).all { s.cells[it * s.width] == FloorPlan.FULL })
        File("build/samples").mkdirs()
        File("build/samples/p.dxf").outputStream().use { s.writeDxf(rect(0f, 0f, 1f, 2f), it) }
        assertNull(FloorPlan.build(VoxelCloud(0.1f).view(), null, 10))
    }

    @Test fun picksFrontSurface() {
        val c = VoxelCloud(0.01f)
        repeat(3) { f -> for ((x, z) in listOf(0f to -2f, 0.03f to -2f, 0f to -4f)) c.add(f, x, 0f, z, 0, 0, 0, 1f) }
        val m = floatArrayOf(1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, -1f, -1f, 0f, 0f, -0.1f, 0f)
        assertEquals(0, Picker.pick(c.view(), null, m, 1000, 1000, 501f, 500f, 20f))
        assertEquals(1, Picker.pick(c.view(), null, m, 1000, 1000, 506f, 500f, 20f))
        assertEquals(-1, Picker.pick(c.view(), null, m, 1000, 1000, 700f, 500f, 20f))
        assertEquals(2, Picker.pick(c.view(), rect(-1f, -5f, 1f, -3f), m, 1000, 1000, 500f, 500f, 20f))
    }

    @Test fun storeRoundTripKeepsVoxels() {
        val c = surface(0.01f, 1f) { x, _ -> x }; c.add(9, 5f, 5f, 5f, 200, 100, 50, 1f, 222)
        val f = File.createTempFile("scan", null); val store = ScanStore(f); store.save(c.view()); store.save(c.view())
        val d = VoxelCloud.restore(store.load())
        assertEquals(c.size, d.size); assertEquals(c.confirmed, d.confirmed); assertEquals(200, d.r(c.size - 1)); assertEquals(222, d.confidence(c.size - 1))
        // Scans saved by version 0.2 of the app must still open.
        val new = f.readBytes(); val old = java.io.ByteArrayOutputStream(); old.write(new, 0, 4); old.write(byteArrayOf(1, 0, 0, 0)); old.write(new, 8, 8)
        for (i in 0 until c.size) old.write(new, 16 + i * 29, 28)
        val v1 = File.createTempFile("scan", null).apply { writeBytes(old.toByteArray()) }
        VoxelCloud.restore(ScanStore(v1).load()).let { assertEquals(c.confirmed, it.confirmed); assertEquals(c.z(77), it.z(77), 0f); assertEquals(0, it.confidence(c.size - 1)) }
        for (i in 0 until c.size) assertEquals(c.z(i), d.z(i), 0f)
        for (i in 0 until c.size step 7) d.add(10, c.x(i), c.y(i), c.z(i), 0, 0, 0, 1f)
        assertEquals(c.size, d.size)
        f.writeBytes(f.readBytes().copyOf(1000)); assertThrows(java.io.IOException::class.java) { store.load() }
        store.delete(); assertFalse(store.exists)
    }

    @Test fun exportCropsToRegion() {
        val c = surface(0.1f, 1f) { _, _ -> 0.05f }
        val o = ByteArrayOutputStream(); Exporter.write(c.view(), rect(0f, 0f, 1f, 1f), ExportFormat.XYZ, o)
        assertEquals(100, o.toString().trim().lines().size)
        File("build/samples").mkdirs()
        File("build/samples/crop.las").outputStream().use { Exporter.write(c.view(), rect(0f, 0f, 1f, 1f), ExportFormat.LAS, it) }
        assertTrue(FloorPlan.build(c.view(), null, 50)!!.minY > 0)
    }
}
