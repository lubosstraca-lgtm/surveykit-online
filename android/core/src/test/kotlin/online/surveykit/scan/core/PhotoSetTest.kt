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
        for (n in 0..1) { set.file(n).writeBytes(ByteArray(1000) { it.toByte() }); set.add(n, 1920, 1080, 1500f, 1500f, 960f, 540f, pose) }
        val c = VoxelCloud(.01f); repeat(3) { c.add(it, -1f, 2.2f, 2.5f, 1, 2, 3, 1f) }
        File("build/samples").mkdirs(); File("build/samples/photos.zip").outputStream().use { set.export(c.view(), it) }
        assertEquals(2, set.count); set.clear(); assertEquals(0, set.count)
    }
}
