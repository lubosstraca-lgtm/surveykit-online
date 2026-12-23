package online.surveykit.scan

import android.opengl.GLES11Ext
import android.opengl.GLES30.*
import com.google.ar.core.Coordinates2d
import com.google.ar.core.Frame
import online.surveykit.scan.core.Region
import online.surveykit.scan.core.VoxelCloud
import java.nio.ByteBuffer
import java.nio.ByteOrder

private fun program(vs: String, fs: String): Int {
    val p = glCreateProgram()
    for ((type, src) in listOf(GL_VERTEX_SHADER to vs, GL_FRAGMENT_SHADER to fs)) {
        val s = glCreateShader(type)
        glShaderSource(s, "#version 300 es\n$src")
        glCompileShader(s)
        val ok = IntArray(1)
        glGetShaderiv(s, GL_COMPILE_STATUS, ok, 0)
        check(ok[0] != 0) { glGetShaderInfoLog(s) }
        glAttachShader(p, s)
    }
    glLinkProgram(p)
    return p
}

/** Draws the ARCore camera image behind everything. Create on the GL thread. */
class CameraBackground {
    val texture = IntArray(1).also { glGenTextures(1, it, 0) }[0]
    private val prog = program(
        "layout(location=0) in vec2 p; layout(location=1) in vec2 t; out vec2 uv; void main(){ uv = t; gl_Position = vec4(p, 0., 1.); }",
        "#extension GL_OES_EGL_image_external_essl3 : require\nprecision mediump float; in vec2 uv; uniform samplerExternalOES s; out vec4 o; void main(){ o = texture(s, uv); }",
    )
    private val ndc = floats(8).apply { put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)); rewind() }
    private val uv = floats(8)
    private var ready = false

    init {
        glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture)
        for (f in listOf(GL_TEXTURE_MIN_FILTER, GL_TEXTURE_MAG_FILTER)) glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, f, GL_LINEAR)
        for (w in listOf(GL_TEXTURE_WRAP_S, GL_TEXTURE_WRAP_T)) glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, w, GL_CLAMP_TO_EDGE)
    }

    fun draw(frame: Frame) {
        if (frame.timestamp == 0L) return
        if (!ready || frame.hasDisplayGeometryChanged()) {
            frame.transformCoordinates2d(Coordinates2d.OPENGL_NORMALIZED_DEVICE_COORDINATES, ndc, Coordinates2d.TEXTURE_NORMALIZED, uv)
            ndc.rewind(); uv.rewind()
            ready = true
        }
        glDisable(GL_DEPTH_TEST)
        glDepthMask(false)
        glUseProgram(prog)
        glActiveTexture(GL_TEXTURE0)
        glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture)
        glBindBuffer(GL_ARRAY_BUFFER, 0)
        glEnableVertexAttribArray(0); glVertexAttribPointer(0, 2, GL_FLOAT, false, 0, ndc)
        glEnableVertexAttribArray(1); glVertexAttribPointer(1, 2, GL_FLOAT, false, 0, uv)
        glDrawArrays(GL_TRIANGLE_STRIP, 0, 4)
        glDisableVertexAttribArray(0); glDisableVertexAttribArray(1)
        glDepthMask(true)
    }

    private fun floats(n: Int) = ByteBuffer.allocateDirect(n * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
}

/** Mirrors a [VoxelCloud] into vertex buffers. Create on the GL thread. */
class PointRenderer {
    private val prog = program(
        """layout(location=0) in vec3 pos; layout(location=1) in vec4 col; uniform mat4 mvp; uniform float px; uniform float size; out vec3 c;
           void main(){ gl_Position = mvp * vec4(pos, 1.); gl_PointSize = clamp(px * size / gl_Position.w, max(1., 2. * size), 60.); c = col.rgb;
             if (col.a * 255. < ${VoxelCloud.MIN_HITS}. - .5) { gl_Position = vec4(2., 2., 2., 1.); gl_PointSize = 1.; } }""",
        "precision mediump float; in vec3 c; out vec4 o; void main(){ o = vec4(c, 1.); }",
    )
    private val uMvp = glGetUniformLocation(prog, "mvp")
    private val uPx = glGetUniformLocation(prog, "px")
    private val uSize = glGetUniformLocation(prog, "size")
    private val chunks = ArrayList<IntArray>() // vao, vbo
    private val staging = ByteBuffer.allocateDirect(CHUNK * STRIDE).order(ByteOrder.nativeOrder())
    private var uploaded = 0
    private var roll = 0
    private var region: Region? = null
    private var byConfidence = false

    fun reset() { uploaded = 0; roll = 0 }

    /** New points go up at once; older ones, which keep being averaged, are refreshed one chunk per frame. */
    fun sync(cloud: VoxelCloud, region: Region?, byConfidence: Boolean) {
        if (region !== this.region || byConfidence != this.byConfidence) {
            this.region = region
            this.byConfidence = byConfidence
            reset()
        }
        while (uploaded < cloud.size) {
            val to = minOf(cloud.size, (uploaded / CHUNK + 1) * CHUNK)
            upload(cloud, uploaded, to)
            uploaded = to
        }
        val n = (cloud.size + CHUNK - 1) / CHUNK
        if (n > 0) {
            roll = (roll + 1) % n
            upload(cloud, roll * CHUNK, minOf(cloud.size, (roll + 1) * CHUNK))
        }
    }

    private fun upload(c: VoxelCloud, from: Int, to: Int) {
        val n = from / CHUNK
        if (n == chunks.size) {
            val vao = IntArray(1); val vbo = IntArray(1)
            glGenVertexArrays(1, vao, 0); glGenBuffers(1, vbo, 0)
            glBindVertexArray(vao[0]); glBindBuffer(GL_ARRAY_BUFFER, vbo[0])
            glBufferData(GL_ARRAY_BUFFER, CHUNK * STRIDE, null, GL_DYNAMIC_DRAW)
            glEnableVertexAttribArray(0); glVertexAttribPointer(0, 3, GL_FLOAT, false, STRIDE, 0)
            glEnableVertexAttribArray(1); glVertexAttribPointer(1, 4, GL_UNSIGNED_BYTE, true, STRIDE, 12)
            glBindVertexArray(0)
            chunks.add(intArrayOf(vao[0], vbo[0]))
        }
        staging.clear()
        val r = region
        for (i in from until to) {
            val hits = if (r == null || r.contains(c.x(i), c.y(i), c.z(i))) c.hits(i) else 0 // 0 hides the point
            staging.putFloat(c.x(i)).putFloat(c.y(i)).putFloat(c.z(i))
            if (byConfidence) {
                // Red at the acceptance limit, yellow in the middle, green at full confidence, grey if unknown.
                val k = c.confidence(i)
                val t = ((k - ScanRenderer.MIN_CONFIDENCE) / (255f - ScanRenderer.MIN_CONFIDENCE)).coerceIn(0f, 1f)
                if (k == 0) staging.put(120).put(120).put(120)
                else staging.put((220 * minOf(1f, 2 - 2 * t)).toInt().toByte()).put((200 * minOf(1f, 2 * t)).toInt().toByte()).put(40)
            } else staging.put(c.r(i).toByte()).put(c.g(i).toByte()).put(c.b(i).toByte())
            staging.put(hits.toByte())
        }
        staging.flip()
        glBindBuffer(GL_ARRAY_BUFFER, chunks[n][1])
        glBufferSubData(GL_ARRAY_BUFFER, from % CHUNK * STRIDE, staging.remaining(), staging)
        glBindBuffer(GL_ARRAY_BUFFER, 0)
    }

    /** [pointPx] is the size in pixels of a point one metre away. */
    fun draw(mvp: FloatArray, pointPx: Float, size: Float) {
        glEnable(GL_DEPTH_TEST)
        glUseProgram(prog)
        glUniformMatrix4fv(uMvp, 1, false, mvp, 0)
        glUniform1f(uPx, pointPx)
        glUniform1f(uSize, size)
        for ((n, c) in chunks.withIndex()) {
            val count = minOf(CHUNK, uploaded - n * CHUNK)
            if (count <= 0) break
            glBindVertexArray(c[0])
            glDrawArrays(GL_POINTS, 0, count)
        }
        glBindVertexArray(0)
    }

    private companion object { const val CHUNK = 65536; const val STRIDE = 16 }
}

/** Measured points and the line between them, drawn over everything. Create on the GL thread. */
class MarkRenderer {
    private val prog = program(
        "layout(location=0) in vec3 pos; uniform mat4 mvp; void main(){ gl_Position = mvp * vec4(pos, 1.); gl_PointSize = 28.; }",
        "precision mediump float; uniform vec4 col; out vec4 o; void main(){ o = col; }",
    )
    private val buffer = ByteBuffer.allocateDirect(24).order(ByteOrder.nativeOrder()).asFloatBuffer()

    fun draw(mvp: FloatArray, points: List<FloatArray>) {
        if (points.isEmpty()) return
        buffer.clear()
        points.forEach { buffer.put(it) }
        buffer.rewind()
        glDisable(GL_DEPTH_TEST)
        glUseProgram(prog)
        glUniformMatrix4fv(glGetUniformLocation(prog, "mvp"), 1, false, mvp, 0)
        glUniform4f(glGetUniformLocation(prog, "col"), 0.98f, 0.57f, 0.01f, 1f)
        glBindVertexArray(0)
        glBindBuffer(GL_ARRAY_BUFFER, 0)
        glEnableVertexAttribArray(0); glVertexAttribPointer(0, 3, GL_FLOAT, false, 0, buffer)
        glLineWidth(6f)
        if (points.size == 2) glDrawArrays(GL_LINES, 0, 2)
        glDrawArrays(GL_POINTS, 0, points.size)
        glDisableVertexAttribArray(0)
    }
}
