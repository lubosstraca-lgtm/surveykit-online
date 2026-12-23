package online.surveykit.scan.core

import java.nio.ByteBuffer
import kotlin.math.abs

/** One image plane as delivered by the camera API. Depth buffers must be little endian. */
class Plane(val data: ByteBuffer, val rowStride: Int, val pixelStride: Int)

class DepthFrame(
    val width: Int, val height: Int,
    /** 16 bit unsigned millimetres, 0 = no data. */
    val depth: Plane,
    /** 8 bit, 0..255. */
    val confidence: Plane,
    /** Pinhole intrinsics already scaled to the depth image size. */
    val fx: Float, val fy: Float, val cx: Float, val cy: Float,
)

/** Where the points get their colour from. */
interface ColorSource {
    /** [u], [v]: position in the depth image, 0..1. */
    fun sample(u: Float, v: Float, out: IntArray)
}

/** Three bytes per pixel, covering the same view as the depth image. */
class RgbFrame(val width: Int, val height: Int, val data: ByteArray) : ColorSource {
    override fun sample(u: Float, v: Float, out: IntArray) {
        val p = ((v * height).toInt().coerceIn(0, height - 1) * width + (u * width).toInt().coerceIn(0, width - 1)) * 3
        for (i in 0..2) out[i] = data[p + i].toInt() and 0xFF
    }
}

class ColorFrame(
    val width: Int, val height: Int,
    val y: Plane, val u: Plane, val v: Plane,
    /** Affine map from normalized depth coordinates to colour pixels: [x0, y0, dxdu, dydu, dxdv, dydv]. */
    val map: FloatArray,
) : ColorSource {
    override fun sample(u: Float, v: Float, out: IntArray) {
        val x = (map[0] + map[2] * u + map[4] * v).toInt().coerceIn(0, width - 1)
        val y = (map[1] + map[3] * u + map[5] * v).toInt().coerceIn(0, height - 1)
        val luma = (this.y.data.get(y * this.y.rowStride + x * this.y.pixelStride).toInt() and 0xFF).toFloat()
        val cb = (this.u.data.get(y / 2 * this.u.rowStride + x / 2 * this.u.pixelStride).toInt() and 0xFF) - 128f
        val cr = (this.v.data.get(y / 2 * this.v.rowStride + x / 2 * this.v.pixelStride).toInt() and 0xFF) - 128f
        out[0] = (luma + 1.402f * cr).toInt().coerceIn(0, 255)
        out[1] = (luma - 0.344f * cb - 0.714f * cr).toInt().coerceIn(0, 255)
        out[2] = (luma + 1.772f * cb).toInt().coerceIn(0, 255)
    }
}

object DepthProjector {
    /**
     * Adds the reliable pixels of one depth frame to [cloud].
     * [pose] is a column-major 4x4 camera-to-cloud matrix (camera looks along -Z, Y up).
     */
    fun integrate(
        cloud: VoxelCloud, frameId: Int, d: DepthFrame, c: ColorSource, pose: FloatArray,
        minConfidence: Int, minRange: Float, maxRange: Float,
        onPoint: ((x: Float, y: Float, z: Float, w: Float) -> Unit)? = null,
    ) {
        val rgb = IntArray(3)
        for (py in 0 until d.height - 1) for (px in 0 until d.width - 1) {
            val conf = d.confidence.data.get(py * d.confidence.rowStride + px * d.confidence.pixelStride).toInt() and 0xFF
            if (conf < minConfidence) continue
            val mm = depthAt(d, px, py)
            val z = mm * 0.001f
            if (mm == 0 || z < minRange || z > maxRange) continue
            // Pixels on a depth edge blend foreground and background ("flying pixels").
            if (isEdge(mm, depthAt(d, px + 1, py)) || isEdge(mm, depthAt(d, px, py + 1))) continue

            val x = (px + 0.5f - d.cx) * z / d.fx
            val y = (d.cy - py - 0.5f) * z / d.fy
            val wx = pose[0] * x + pose[4] * y - pose[8] * z + pose[12]
            val wy = pose[1] * x + pose[5] * y - pose[9] * z + pose[13]
            val wz = pose[2] * x + pose[6] * y - pose[10] * z + pose[14]

            c.sample((px + 0.5f) / d.width, (py + 0.5f) / d.height, rgb)
            // Depth error grows roughly with distance squared, so close observations count more.
            val w = conf / 255f / (z * z)
            cloud.add(frameId, wx, wy, wz, rgb[0], rgb[1], rgb[2], w, conf)
            onPoint?.invoke(wx, wy, wz, w)
        }
    }

    /** Depth in metres, 0 if there is none that can be trusted. */
    internal fun reliableDepth(d: DepthFrame, x: Int, y: Int, minConfidence: Int): Float {
        val conf = d.confidence.data.get(y * d.confidence.rowStride + x * d.confidence.pixelStride).toInt() and 0xFF
        return if (conf < minConfidence) 0f else depthAt(d, x, y) * 0.001f
    }

    private fun depthAt(d: DepthFrame, x: Int, y: Int) =
        d.depth.data.getShort(y * d.depth.rowStride + x * d.depth.pixelStride).toInt() and 0xFFFF

    private fun isEdge(a: Int, b: Int) = b != 0 && abs(a - b) > a * 0.05f
}
