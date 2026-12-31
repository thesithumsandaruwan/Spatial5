package dev.spatial5.ui

import android.content.Context
import android.opengl.GLES20.*
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import android.util.AttributeSet
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.ShortBuffer
import javax.microedition.khronos.egl.EGL10
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.egl.EGLDisplay
import javax.microedition.khronos.opengles.GL10
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.tan

/**
 * Real-time 3D scene: a white dummy head (real bust scan) that turns with your head,
 * surrounded by virtual speakers fixed in the room that glow with the music.
 * Uses static GPU VBOs/IBOs, cached GL locations, and zero per-frame heap allocations.
 * Renders only when something changes (no idle GPU work).
 */
class HeadSceneView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : GLSurfaceView(context, attrs) {

    class Speaker(val azimuth: Float, val level: Float, val ambient: Boolean)

    private val renderer = SceneRenderer { context.assets.open("head.bin") }

    init {
        setEGLContextClientVersion(2)
        setEGLConfigChooser(MsaaChooser())
        setRenderer(renderer)
        renderMode = RENDERMODE_WHEN_DIRTY
    }

    fun setBackground(argb: Int, dark: Boolean) {
        renderer.setBackground(
            ((argb shr 16) and 255) / 255f,
            ((argb shr 8) and 255) / 255f,
            (argb and 255) / 255f,
            dark
        )
        requestRender()
    }

    /** Allocation-free update path called per-VSync from the UI thread. */
    fun update(yaw: Float, active: Boolean, count: Int, azimuths: FloatArray, levels: FloatArray, ambients: BooleanArray) {
        if (renderer.tryUpdate(yaw, active, count, azimuths, levels, ambients)) requestRender()
    }

    /** Convenience overload for callers with a Speaker list. */
    fun update(yaw: Float, speakers: List<Speaker>, active: Boolean) {
        val n = speakers.size.coerceAtMost(MAX_SPEAKERS)
        val az = FloatArray(n); val lv = FloatArray(n); val am = BooleanArray(n)
        for (i in 0 until n) { az[i] = speakers[i].azimuth; lv[i] = speakers[i].level; am[i] = speakers[i].ambient }
        update(yaw, active, n, az, lv, am)
    }

    companion object {
        const val MAX_SPEAKERS = 8
        private const val RING = 2.15f
        private const val TAG = "HeadScene"

        private fun floatBuffer(a: FloatArray): FloatBuffer =
            ByteBuffer.allocateDirect(a.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(a); position(0) }
        private fun shortBuffer(a: ShortArray): ShortBuffer =
            ByteBuffer.allocateDirect(a.size * 2).order(ByteOrder.nativeOrder()).asShortBuffer().apply { put(a); position(0) }
    }

    private class MsaaChooser : EGLConfigChooser {
        override fun chooseConfig(egl: EGL10, display: EGLDisplay): EGLConfig {
            fun pick(samples: Int): EGLConfig? {
                val attrs = intArrayOf(
                    EGL10.EGL_RED_SIZE, 8, EGL10.EGL_GREEN_SIZE, 8, EGL10.EGL_BLUE_SIZE, 8,
                    EGL10.EGL_DEPTH_SIZE, 16, EGL10.EGL_RENDERABLE_TYPE, 4,
                    EGL10.EGL_SAMPLE_BUFFERS, if (samples > 0) 1 else 0, EGL10.EGL_SAMPLES, samples, EGL10.EGL_NONE)
                val out = arrayOfNulls<EGLConfig>(1); val n = IntArray(1)
                return if (egl.eglChooseConfig(display, attrs, out, 1, n) && n[0] > 0) out[0] else null
            }
            return pick(4) ?: pick(0) ?: throw IllegalStateException("no EGL config")
        }
    }

    // ------------------------------------------------------------------ renderer

    private class GpuMesh(val vboId: Int, val iboId: Int, val count: Int)

    private class SceneRenderer(private val headAsset: () -> java.io.InputStream) : Renderer {
        // Shared UI <-> GL state guarded by a tiny uncontended lock (copies <= 8 floats, zero allocations).
        private val stateLock = Any()
        private var uiYaw = 0f
        private var uiActive = false
        private var uiCount = 0
        private val uiAz = FloatArray(MAX_SPEAKERS)
        private val uiLv = FloatArray(MAX_SPEAKERS)
        private val uiAmb = BooleanArray(MAX_SPEAKERS)
        private val uiBg = floatArrayOf(0f, 0f, 0f)
        private var uiDark = true

        // GL-thread snapshot & reusable uniforms (zero per-frame allocations).
        private var yaw = 0f
        private var active = false
        private var count = 0
        private val az = FloatArray(MAX_SPEAKERS)
        private val lv = FloatArray(MAX_SPEAKERS)
        private val amb = BooleanArray(MAX_SPEAKERS)
        private val bg = floatArrayOf(0f, 0f, 0f)
        private var dark = true

        private val ringColor = FloatArray(4)
        private val haloColor = FloatArray(4)
        private val skinDark = floatArrayOf(0.95f, 0.94f, 0.92f)
        private val skinLight = floatArrayOf(0.93f, 0.92f, 0.90f)
        private val zeroGlow = floatArrayOf(0f, 0f, 0f)
        private val glowDirect = floatArrayOf(0.04f, 0.52f, 1f)
        private val glowAmbient = floatArrayOf(0.39f, 0.82f, 1f)
        private val bodyDark = floatArrayOf(0.20f, 0.20f, 0.22f)
        private val bodyLight = floatArrayOf(0.80f, 0.80f, 0.83f)

        // Programs + cached uniform/attribute locations.
        private var prog = 0
        private var uMvp = -1; private var uModel = -1; private var uColor = -1
        private var uEye = -1; private var uGlow = -1; private var uEmissive = -1; private var uBg = -1
        private var aPos = -1; private var aNor = -1

        private var flatProg = 0
        private var fMvp = -1; private var fColor = -1; private var fPos = -1; private var fAlpha = -1

        private var head: GpuMesh? = null
        private var sphere: GpuMesh? = null
        private var ringVbo = 0; private var ringCount = 0
        private var haloVbo = 0
        private val proj = FloatArray(16); private val view = FloatArray(16)
        private val model = FloatArray(16); private val mvp = FloatArray(16); private val tmp = FloatArray(16)
        private val eye = floatArrayOf(0f, 2.6f, 6.2f)

        fun setBackground(r: Float, g: Float, b: Float, isDark: Boolean) = synchronized(stateLock) {
            uiBg[0] = r; uiBg[1] = g; uiBg[2] = b; uiDark = isDark
        }

        fun tryUpdate(newYaw: Float, newActive: Boolean, newCount: Int, newAz: FloatArray, newLv: FloatArray, newAmb: BooleanArray): Boolean {
            val n = newCount.coerceIn(0, MAX_SPEAKERS)
            synchronized(stateLock) {
                var changed = abs(newYaw - uiYaw) > 0.05f || newActive != uiActive || n != uiCount
                if (!changed) {
                    for (i in 0 until n) {
                        if (abs(newLv[i] - uiLv[i]) > 0.01f || abs(newAz[i] - uiAz[i]) > 0.05f || newAmb[i] != uiAmb[i]) {
                            changed = true; break
                        }
                    }
                }
                if (!changed) return false
                uiYaw = newYaw; uiActive = newActive; uiCount = n
                System.arraycopy(newAz, 0, uiAz, 0, n)
                System.arraycopy(newLv, 0, uiLv, 0, n)
                System.arraycopy(newAmb, 0, uiAmb, 0, n)
                return true
            }
        }

        override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
            prog = program(HeadMesh.VS, HeadMesh.FS)
            uMvp = glGetUniformLocation(prog, "uMvp")
            uModel = glGetUniformLocation(prog, "uModel")
            uColor = glGetUniformLocation(prog, "uColor")
            uEye = glGetUniformLocation(prog, "uEye")
            uGlow = glGetUniformLocation(prog, "uGlow")
            uEmissive = glGetUniformLocation(prog, "uEmissive")
            uBg = glGetUniformLocation(prog, "uBg")
            aPos = glGetAttribLocation(prog, "aPos")
            aNor = glGetAttribLocation(prog, "aNor")

            flatProg = program(HeadMesh.FLAT_VS, HeadMesh.FLAT_FS)
            fMvp = glGetUniformLocation(flatProg, "uMvp")
            fColor = glGetUniformLocation(flatProg, "uColor")
            fPos = glGetAttribLocation(flatProg, "aPos")
            fAlpha = glGetAttribLocation(flatProg, "aAlpha")

            val headData = try { HeadMesh.load(headAsset()) } catch (_: Throwable) { HeadMesh.procedural() }
            head = uploadMesh(headData)
            sphere = uploadMesh(HeadMesh.sphere(18, 12))
            ringVbo = buildRingVbo()
            haloVbo = buildHaloVbo()
            glEnable(GL_DEPTH_TEST)
        }

        override fun onSurfaceChanged(gl: GL10?, w: Int, h: Int) {
            glViewport(0, 0, w, h)
            val aspect = w.toFloat() / max(1, h)
            // Fit the speaker ring horizontally whatever the shape of the view; head sits in the lower part,
            // leaving room for the title overlay.
            val hHalf = Math.toRadians(19.0)
            val vfov = Math.toDegrees(2 * atan(tan(hHalf) / aspect)).toFloat().coerceIn(30f, 62f)
            Matrix.perspectiveM(proj, 0, vfov, aspect, 1f, 30f)
            Matrix.setLookAtM(view, 0, eye[0], eye[1], eye[2], 0f, 0.05f, 0f, 0f, 1f, 0f)
        }

        override fun onDrawFrame(gl: GL10?) {
            val hMesh = head ?: return
            val sMesh = sphere ?: return
            synchronized(stateLock) {
                yaw = uiYaw; active = uiActive; count = uiCount; dark = uiDark
                bg[0] = uiBg[0]; bg[1] = uiBg[1]; bg[2] = uiBg[2]
                System.arraycopy(uiAz, 0, az, 0, count)
                System.arraycopy(uiLv, 0, lv, 0, count)
                System.arraycopy(uiAmb, 0, amb, 0, count)
            }

            glClearColor(bg[0], bg[1], bg[2], 1f)
            glClear(GL_COLOR_BUFFER_BIT or GL_DEPTH_BUFFER_BIT)

            // Orbit ring (transparent, no depth write).
            glEnable(GL_BLEND); glBlendFunc(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA); glDepthMask(false)
            Matrix.setIdentityM(model, 0)
            val ringAlpha = if (active) 0.35f else 0.18f
            if (dark) { ringColor[0] = 1f; ringColor[1] = 1f; ringColor[2] = 1f; ringColor[3] = ringAlpha }
            else { ringColor[0] = 0f; ringColor[1] = 0f; ringColor[2] = 0f; ringColor[3] = ringAlpha * 0.6f }
            flat(ringVbo, ringCount, GL_TRIANGLE_STRIP, ringColor)
            glDepthMask(true); glDisable(GL_BLEND)

            // Head (rotates with the listener). +yaw = turned to the user's left = toward screen right (mirror view).
            Matrix.setRotateM(model, 0, yaw, 0f, 1f, 0f)
            draw(hMesh, if (dark) skinDark else skinLight, 0f, zeroGlow)

            // Speakers (fixed in the room).
            val body = if (dark) bodyDark else bodyLight
            for (i in 0 until count) {
                val a = Math.toRadians(az[i].toDouble())
                val s = sin(a).toFloat(); val c = cos(a).toFloat()
                Matrix.setIdentityM(model, 0)
                Matrix.translateM(model, 0, s * RING, 0f, c * RING)
                val size = (if (amb[i]) 0.09f else 0.12f) * (1f + 0.3f * lv[i])
                Matrix.scaleM(model, 0, size, size, size)
                draw(sMesh, body, if (active) 0.35f + 0.9f * lv[i] else 0.12f, if (amb[i]) glowAmbient else glowDirect)
            }
            if (active && count > 0) {
                // Additive glow reads as light on a dark background; on a light one it just washes
                // out to white, so blend normally there.
                glEnable(GL_BLEND); glBlendFunc(GL_SRC_ALPHA, if (dark) GL_ONE else GL_ONE_MINUS_SRC_ALPHA); glDepthMask(false)
                val k = if (dark) 1f else 0.45f
                for (i in 0 until count) {
                    val a = Math.toRadians(az[i].toDouble())
                    val x = (sin(a) * RING).toFloat(); val z = (cos(a) * RING).toFloat()
                    Matrix.setIdentityM(model, 0)
                    Matrix.translateM(model, 0, x, 0f, z)
                    // Billboard: face the camera.
                    Matrix.rotateM(model, 0, Math.toDegrees(atan2((eye[0] - x).toDouble(), (eye[2] - z).toDouble())).toFloat(), 0f, 1f, 0f)
                    Matrix.rotateM(model, 0, -Math.toDegrees(atan2(eye[1].toDouble(), hypot((eye[0] - x).toDouble(), (eye[2] - z).toDouble()))).toFloat(), 1f, 0f, 0f)
                    val r = (if (amb[i]) 0.32f else 0.42f) * (0.7f + 0.8f * lv[i])
                    Matrix.scaleM(model, 0, r, r, r)
                    if (amb[i]) {
                        haloColor[0] = 0.39f; haloColor[1] = 0.82f; haloColor[2] = 1f; haloColor[3] = (0.22f + 0.4f * lv[i]) * k
                    } else {
                        haloColor[0] = 0.10f; haloColor[1] = 0.55f; haloColor[2] = 1f; haloColor[3] = (0.25f + 0.5f * lv[i]) * k
                    }
                    flat(haloVbo, 34, GL_TRIANGLE_FAN, haloColor)
                }
                glDepthMask(true); glDisable(GL_BLEND)
            }
        }

        private fun draw(m: GpuMesh, color: FloatArray, emissive: Float, glow: FloatArray) {
            glUseProgram(prog)
            Matrix.multiplyMM(tmp, 0, view, 0, model, 0)
            Matrix.multiplyMM(mvp, 0, proj, 0, tmp, 0)
            glUniformMatrix4fv(uMvp, 1, false, mvp, 0)
            glUniformMatrix4fv(uModel, 1, false, model, 0)
            glUniform3fv(uColor, 1, color, 0)
            glUniform3fv(uEye, 1, eye, 0)
            glUniform3fv(uGlow, 1, glow, 0)
            glUniform1f(uEmissive, emissive)
            glUniform3fv(uBg, 1, bg, 0)
            glBindBuffer(GL_ARRAY_BUFFER, m.vboId)
            glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, m.iboId)
            glEnableVertexAttribArray(aPos); glVertexAttribPointer(aPos, 3, GL_FLOAT, false, 24, 0)
            glEnableVertexAttribArray(aNor); glVertexAttribPointer(aNor, 3, GL_FLOAT, false, 24, 12)
            glDrawElements(GL_TRIANGLES, m.count, GL_UNSIGNED_SHORT, 0)
            glDisableVertexAttribArray(aPos); glDisableVertexAttribArray(aNor)
            glBindBuffer(GL_ARRAY_BUFFER, 0); glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, 0)
        }

        private fun flat(vboId: Int, count: Int, mode: Int, rgba: FloatArray) {
            glUseProgram(flatProg)
            Matrix.multiplyMM(tmp, 0, view, 0, model, 0)
            Matrix.multiplyMM(mvp, 0, proj, 0, tmp, 0)
            glUniformMatrix4fv(fMvp, 1, false, mvp, 0)
            glUniform4fv(fColor, 1, rgba, 0)
            glBindBuffer(GL_ARRAY_BUFFER, vboId)
            glEnableVertexAttribArray(fPos); glVertexAttribPointer(fPos, 3, GL_FLOAT, false, 16, 0)
            glEnableVertexAttribArray(fAlpha); glVertexAttribPointer(fAlpha, 1, GL_FLOAT, false, 16, 12)
            glDrawArrays(mode, 0, count)
            glDisableVertexAttribArray(fPos); glDisableVertexAttribArray(fAlpha)
            glBindBuffer(GL_ARRAY_BUFFER, 0)
        }

        private fun uploadMesh(data: HeadMesh.Data): GpuMesh {
            val ids = IntArray(2)
            glGenBuffers(2, ids, 0)
            val vb = floatBuffer(data.vertices)
            glBindBuffer(GL_ARRAY_BUFFER, ids[0])
            glBufferData(GL_ARRAY_BUFFER, data.vertices.size * 4, vb, GL_STATIC_DRAW)
            val ib = shortBuffer(data.indices)
            glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, ids[1])
            glBufferData(GL_ELEMENT_ARRAY_BUFFER, data.indices.size * 2, ib, GL_STATIC_DRAW)
            glBindBuffer(GL_ARRAY_BUFFER, 0)
            glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, 0)
            return GpuMesh(ids[0], ids[1], data.indices.size)
        }

        private fun uploadArray(data: FloatArray): Int {
            val ids = IntArray(1)
            glGenBuffers(1, ids, 0)
            glBindBuffer(GL_ARRAY_BUFFER, ids[0])
            glBufferData(GL_ARRAY_BUFFER, data.size * 4, floatBuffer(data), GL_STATIC_DRAW)
            glBindBuffer(GL_ARRAY_BUFFER, 0)
            return ids[0]
        }

        private fun buildRingVbo(): Int {
            val n = 128; val r = RING; val w = 0.010f
            val f = FloatArray((n + 1) * 2 * 4)
            for (i in 0..n) {
                val a = 2 * PI * i / n
                for (j in 0..1) {
                    val rr = r + if (j == 0) -w else w
                    val o = (i * 2 + j) * 4
                    f[o] = (sin(a) * rr).toFloat(); f[o + 1] = 0f; f[o + 2] = (cos(a) * rr).toFloat(); f[o + 3] = 1f
                }
            }
            ringCount = (n + 1) * 2
            return uploadArray(f)
        }

        /** Unit disc in the XY plane, alpha 1 at the centre fading to 0: a soft glow sprite. */
        private fun buildHaloVbo(): Int {
            val n = 32; val f = FloatArray((n + 2) * 4)
            f[3] = 1f
            for (i in 0..n) { val a = 2 * PI * i / n; val o = (i + 1) * 4; f[o] = cos(a).toFloat(); f[o + 1] = sin(a).toFloat() }
            return uploadArray(f)
        }

        companion object {
            private fun program(vs: String, fs: String): Int {
                fun shader(type: Int, src: String) = glCreateShader(type).also {
                    glShaderSource(it, src); glCompileShader(it)
                    val ok = IntArray(1); glGetShaderiv(it, GL_COMPILE_STATUS, ok, 0)
                    if (ok[0] == 0) Log.e(TAG, "Shader compile error: ${glGetShaderInfoLog(it)}")
                }
                val v = shader(GL_VERTEX_SHADER, vs)
                val f = shader(GL_FRAGMENT_SHADER, fs)
                return glCreateProgram().also {
                    glAttachShader(it, v); glAttachShader(it, f); glLinkProgram(it)
                    glDeleteShader(v); glDeleteShader(f)
                }
            }
        }
    }
}
