package com.ethercam.app

import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.os.Handler
import android.os.Looper
import android.view.Surface
import androidx.camera.core.SurfaceRequest
import androidx.core.content.ContextCompat
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/**
 * Live preview: CameraX frames land in a SurfaceTexture (external OES
 * texture); one GLES 2.0 shader applies the look (same maths as LookMath)
 * and draws them into the preview rectangle. Works on every Android 5 GPU.
 */
class PreviewRenderer(private val view: GLSurfaceView) : GLSurfaceView.Renderer {
    private val main = Handler(Looper.getMainLooper())
    private var st: SurfaceTexture? = null
    private var pending: SurfaceRequest? = null
    private val stMatrix = FloatArray(16)
    private var prog = 0; private var oesTex = 0; private var lutTex = 0
    private var aPos = 0; private var aUv = 0; private var uSt = 0
    private var uSat = 0; private var uCon = 0; private var uBri = 0; private var uLuma = 0
    private var viewW = 1; private var viewH = 1

    @Volatile var rotation = 90                 /* from CameraX: buffer -> upright, clockwise */
    @Volatile var rect = Rect(0, 0, 1, 1)      /* preview rectangle, view coordinates (y down) */
    @Volatile private var look: Look? = null
    @Volatile private var lookDirty = true
    @Volatile private var baseSat = 1f
    @Volatile private var baseCon = 1f
    @Volatile private var detail = Detail(0f, 0f, 0f)
    @Volatile private var texW = 1440; @Volatile private var texH = 1080
    private var uDetail = 0; private var uCoring = 0; private var uLimit = 0; private var uTexel = 0

    fun setDetail(d: Detail) { detail = d; view.requestRender() }

    /* manual white balance: per-channel gains on the camera picture (1 = off) */
    @Volatile var trim = floatArrayOf(1f, 1f, 1f)
        set(v) { field = v; view.requestRender() }
    private var uTrim = 0; private var uRaw = 0

    /* measure: average of the UNPROCESSED camera picture over a region of the
     * frame (display-oriented, 0..1, x right / y down), delivered on the main
     * thread as r, g, b in 0..1. Done inside the next frame, before it is
     * drawn: the region is rendered tiny into a corner, read back, then the
     * normal frame paints over it. */
    private class Measure(val x0: Float, val y0: Float, val x1: Float, val y1: Float, val cb: (FloatArray) -> Unit)
    @Volatile private var measure: Measure? = null
    fun measure(x0: Float, y0: Float, x1: Float, y1: Float, cb: (FloatArray) -> Unit) {
        measure = Measure(x0, y0, x1, y1, cb); view.requestRender()
    }

    @Volatile private var baseBri = 0f
    fun setLook(l: Look, bSat: Float, bCon: Float, bBri: Float = 0f) {
        if (l !== look) lookDirty = true
        look = l; baseSat = bSat; baseCon = bCon; baseBri = bBri; view.requestRender()
    }

    /** CameraX asks for a surface (main thread) */
    fun provide(req: SurfaceRequest) {
        val tex = st ?: run { pending = req; return }
        tex.setDefaultBufferSize(req.resolution.width, req.resolution.height)
        texW = req.resolution.width; texH = req.resolution.height
        val surface = Surface(tex)
        val exec = ContextCompat.getMainExecutor(view.context)
        req.setTransformationInfoListener(exec) { info ->
            /* When the camera writes its orientation into the SurfaceTexture
             * (hasCameraTransform — e.g. Pixel), the transform matrix already
             * turns the frame upright for the device's natural orientation;
             * only the display rotation is left (0: this activity is
             * portrait-locked). Otherwise turn by rotationDegrees ourselves. */
            rotation = if (info.hasCameraTransform()) when (info.targetRotation) {
                Surface.ROTATION_90 -> 90; Surface.ROTATION_180 -> 180; Surface.ROTATION_270 -> 270; else -> 0
            } else info.rotationDegrees
            android.util.Log.i("EtherCam", "preview ${req.resolution} rotationDegrees=${info.rotationDegrees} " +
                "cameraTransform=${info.hasCameraTransform()} target=${info.targetRotation} -> $rotation")
            view.requestRender()
        }
        req.provideSurface(surface, exec) { surface.release() }
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        val t = IntArray(2); GLES20.glGenTextures(2, t, 0)
        oesTex = t[0]; lutTex = t[1]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
        texParams(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_LINEAR)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, lutTex)
        texParams(GLES20.GL_TEXTURE_2D, GLES20.GL_NEAREST)
        lookDirty = true
        prog = program(VS, FS)
        aPos = GLES20.glGetAttribLocation(prog, "aPos"); aUv = GLES20.glGetAttribLocation(prog, "aUv")
        uSt = GLES20.glGetUniformLocation(prog, "uSt")
        uSat = GLES20.glGetUniformLocation(prog, "uSat"); uCon = GLES20.glGetUniformLocation(prog, "uCon")
        uBri = GLES20.glGetUniformLocation(prog, "uBri"); uLuma = GLES20.glGetUniformLocation(prog, "uLuma")
        uDetail = GLES20.glGetUniformLocation(prog, "uDetail"); uCoring = GLES20.glGetUniformLocation(prog, "uCoring")
        uLimit = GLES20.glGetUniformLocation(prog, "uLimit"); uTexel = GLES20.glGetUniformLocation(prog, "uTexel")
        uTrim = GLES20.glGetUniformLocation(prog, "uTrim"); uRaw = GLES20.glGetUniformLocation(prog, "uRaw")
        val tex = SurfaceTexture(oesTex)
        tex.setOnFrameAvailableListener { view.requestRender() }
        val old = st
        main.post {
            st = tex
            old?.release()
            pending?.let { pending = null; provide(it) }
        }
    }

    override fun onSurfaceChanged(gl: GL10?, w: Int, h: Int) { viewW = w; viewH = h }

    override fun onDrawFrame(gl: GL10?) {
        GLES20.glViewport(0, 0, viewW, viewH)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        val tex = st ?: return
        try { tex.updateTexImage() } catch (e: Exception) { return }   /* not attached yet */
        tex.getTransformMatrix(stMatrix)
        val l = look ?: return
        if (lookDirty) {
            lookDirty = false
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, lutTex)
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, 256, 1, 0,
                GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, ByteBuffer.wrap(l.lutBytes()))
        }
        GLES20.glUseProgram(prog)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(prog, "uTex"), 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, lutTex)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(prog, "uLut"), 1)
        GLES20.glUniformMatrix4fv(uSt, 1, false, stMatrix, 0)
        GLES20.glUniform1f(uSat, l.sat * baseSat); GLES20.glUniform1f(uCon, l.con * baseCon)
        GLES20.glUniform1f(uBri, l.bri + baseBri); GLES20.glUniform1f(uLuma, if (l.luma) 1f else 0f)
        val dt = detail
        GLES20.glUniform1f(uDetail, dt.amount); GLES20.glUniform1f(uCoring, dt.coring / 255f)
        GLES20.glUniform1f(uLimit, dt.limit / 255f); GLES20.glUniform2f(uTexel, 1f / texW, 1f / texH)
        val tr = trim
        GLES20.glUniform3f(uTrim, tr[0], tr[1], tr[2])
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, QUAD)
        GLES20.glEnableVertexAttribArray(aPos)
        GLES20.glEnableVertexAttribArray(aUv)

        measure?.let { m ->                       /* raw region -> 16x16 corner -> read back */
            measure = null
            GLES20.glViewport(0, 0, 16, 16)
            GLES20.glUniform1f(uRaw, 1f)
            // display y-down region -> GL texcoords (y up)
            GLES20.glVertexAttribPointer(aUv, 2, GLES20.GL_FLOAT, false, 0,
                uvFor(rotation, m.x0, 1 - m.y1, m.x1, 1 - m.y0))
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            val buf = ByteBuffer.allocateDirect(16 * 16 * 4).order(ByteOrder.nativeOrder())
            GLES20.glReadPixels(0, 0, 16, 16, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf)
            val sum = FloatArray(3)
            for (i in 0 until 256) for (c in 0..2) sum[c] += (buf.get(i * 4 + c).toInt() and 255) / 255f
            val avg = FloatArray(3) { sum[it] / 256f }
            main.post { m.cb(avg) }
            GLES20.glViewport(0, 0, viewW, viewH)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        }

        GLES20.glUniform1f(uRaw, 0f)
        val r = rect
        GLES20.glViewport(r.left, viewH - r.bottom, r.width(), r.height())
        GLES20.glVertexAttribPointer(aUv, 2, GLES20.GL_FLOAT, false, 0, uvFor(rotation))
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    /* display uv -> buffer uv for a buffer that must turn `deg` clockwise to be
     * upright (GL texcoords, y up). Quad order: BL, BR, TL, TR. */
    private fun uvFor(deg: Int, x0: Float = 0f, y0: Float = 0f, x1: Float = 1f, y1: Float = 1f): FloatBuffer {
        val d = floatArrayOf(x0, y0, x1, y0, x0, y1, x1, y1)
        val o = FloatArray(8)
        for (i in 0 until 4) {
            val x = d[i * 2]; val y = d[i * 2 + 1]
            when (((deg % 360) + 360) % 360) {
                /* (the ST matrix flips y, which mirrors the turn direction —
                 * verified on a Pixel 9a: sensor 90 deg) */
                90 -> { o[i * 2] = y; o[i * 2 + 1] = 1 - x }
                180 -> { o[i * 2] = 1 - x; o[i * 2 + 1] = 1 - y }
                270 -> { o[i * 2] = 1 - y; o[i * 2 + 1] = x }
                else -> { o[i * 2] = x; o[i * 2 + 1] = y }
            }
        }
        return fb(o)
    }

    private fun texParams(target: Int, filter: Int) {
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MIN_FILTER, filter)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MAG_FILTER, filter)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
    }

    private fun program(vs: String, fs: String): Int {
        fun sh(type: Int, src: String): Int {
            val s = GLES20.glCreateShader(type)
            GLES20.glShaderSource(s, src); GLES20.glCompileShader(s)
            val ok = IntArray(1); GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
            if (ok[0] == 0) throw RuntimeException("shader: " + GLES20.glGetShaderInfoLog(s))
            return s
        }
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, sh(GLES20.GL_VERTEX_SHADER, vs))
        GLES20.glAttachShader(p, sh(GLES20.GL_FRAGMENT_SHADER, fs))
        GLES20.glLinkProgram(p)
        return p
    }

    companion object {
        private fun fb(a: FloatArray): FloatBuffer =
            ByteBuffer.allocateDirect(a.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(a); position(0) }
        private val QUAD = fb(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))

        private const val VS = """
attribute vec2 aPos;
attribute vec2 aUv;
uniform mat4 uSt;
varying vec2 vTex;
void main() {
    gl_Position = vec4(aPos, 0.0, 1.0);
    vTex = (uSt * vec4(aUv, 0.0, 1.0)).xy;
}"""
        /* LookMath.apply, on the GPU */
        private const val FS = """
#extension GL_OES_EGL_image_external : require
precision mediump float;
uniform samplerExternalOES uTex;
uniform sampler2D uLut;
uniform float uSat, uCon, uBri, uLuma;
uniform float uDetail, uCoring, uLimit, uRaw;
uniform vec3 uTrim;
uniform vec2 uTexel;
varying vec2 vTex;
const vec3 W = vec3(0.299, 0.587, 0.114);
float L(vec2 o) { return dot(texture2D(uTex, vTex + o * uTexel).rgb, W); }
float lut1(float v, int ch) {
    vec4 t = texture2D(uLut, vec2((floor(v * 255.0 + 0.5) + 0.5) / 256.0, 0.5));
    return ch == 0 ? t.r : ch == 1 ? t.g : t.b;
}
void main() {
    vec3 c = texture2D(uTex, vTex).rgb;
    if (uRaw > 0.5) { gl_FragColor = vec4(c, 1.0); return; }      /* measuring */
    c = min(c * uTrim, 1.0);                                       /* manual WB */
    float y = dot(c, W);
    /* camcorder detail (LookMath.detail): luma minus a 3x3 blur, cored,
     * scaled, capped; added after the look like in the stills */
    float det = 0.0;
    if (uDetail > 0.0) {
        float b = y * 0.25
            + (L(vec2(1.0, 0.0)) + L(vec2(-1.0, 0.0)) + L(vec2(0.0, 1.0)) + L(vec2(0.0, -1.0))) * 0.125
            + (L(vec2(1.0, 1.0)) + L(vec2(-1.0, 1.0)) + L(vec2(1.0, -1.0)) + L(vec2(-1.0, -1.0))) * 0.0625;
        float d = y - b;
        d = sign(d) * max(abs(d) - uCoring, 0.0);
        det = clamp(d * uDetail, -uLimit, uLimit);
    }
    c = (y + (c - y) * uSat - 0.5) * uCon + 0.5 + uBri;
    c = clamp(c, 0.0, 1.0);
    if (uLuma > 0.5) {
        float l = dot(c, W);
        c = texture2D(uLut, vec2((floor(l * 255.0 + 0.5) + 0.5) / 256.0, 0.5)).rgb;
    } else {
        c = vec3(lut1(c.r, 0), lut1(c.g, 1), lut1(c.b, 2));
    }
    gl_FragColor = vec4(clamp(c + det, 0.0, 1.0), 1.0);
}"""
    }
}
