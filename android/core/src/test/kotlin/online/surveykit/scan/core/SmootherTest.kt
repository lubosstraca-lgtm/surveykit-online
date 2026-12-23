package online.surveykit.scan.core

import org.junit.Assert.*
import org.junit.Test
import java.util.Random
import kotlin.math.abs
import kotlin.math.sqrt

class SmootherTest {
    private val rnd = Random(3)

    /** Floor and one wall of a 3 m room meeting at x = 0, seen repeatedly with noise that stays per point, plus stray points. */
    private fun corner(noise: Float, voxel: Float = 0.01f, step: Float = 0.01f): VoxelCloud {
        val c = VoxelCloud(voxel)
        val n = (3 / step).toInt()
        fun see(x: Float, y: Float, z: Float) = repeat(3) { c.add(it, x, y, z, 100, 100, 100, 1f) }
        repeat(2) {
            for (a in 0 until n) for (b in 0 until n) {
                see((a + .5f) * step, noise * rnd.nextGaussian().toFloat(), (b + .5f) * step)
                see(noise * rnd.nextGaussian().toFloat(), (a + .5f) * step, (b + .5f) * step)
            }
        }
        repeat(300) { see(.5f + 2 * rnd.nextFloat(), .5f + 2 * rnd.nextFloat(), .3f + 2 * rnd.nextFloat()) }
        return c
    }

    private class Stats(v: CloudView) {
        var flat = 0f; var edge = 0f; var stray = 0
        init {
            var nf = 0; var ne = 0; var f = 0.0; var e = 0.0
            v.forEach(null) { _, x, y, _ ->
                val d = minOf(abs(x), abs(y)).toDouble()
                if (d > 0.2) stray++
                else if (maxOf(x, y) > 0.2f) { f += d * d; nf++ }
                else { e += d * d; ne++ }
            }
            flat = sqrt(f / nf).toFloat(); edge = sqrt(e / ne).toFloat()
        }
        override fun toString() = "flat %.1f mm, corner %.1f mm, stray %d".format(flat * 1000, edge * 1000, stray)
    }

    @Test fun removesNoiseKeepsCorner() {
        for ((noise, radius) in listOf(0.005f to 0.03f, 0.01f to 0.06f, 0.02f to 0.1f)) {
            val c = corner(noise)
            val t = System.nanoTime()
            val s = Smoother.smooth(c.view(), radius)
            val ms = (System.nanoTime() - t) / 1_000_000
            val before = Stats(c.view()); val after = Stats(s.view())
            println("SMOOTH noise ${noise * 1000} mm radius $radius: $before -> $after; ${c.size} -> ${s.size} points, $ms ms")
            assertTrue(after.flat < before.flat * 0.35f)
            assertTrue(after.edge < before.edge * 1.1f)
            assertTrue(before.stray > 200 && after.stray < before.stray * 0.05f)
            assertEquals(s.size, s.confirmed)
        }
    }

    @Test fun leavesCleanScanAndColoursAlone() {
        val c = corner(0f)
        val s = Smoother.smooth(c.view(), 0.03f)
        val a = Stats(s.view())
        println("SMOOTH clean: ${Stats(c.view())} -> $a")
        assertTrue(a.flat < 0.0005f && a.edge < 0.002f)
        assertEquals(100, s.r(5))
        assertEquals(0, Smoother.smooth(VoxelCloud(0.01f).view(), 0.03f).size)
    }
}
