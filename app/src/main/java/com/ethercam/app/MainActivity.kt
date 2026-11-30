package com.ethercam.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.net.Uri
import android.opengl.GLSurfaceView
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Size
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.OrientationEventListener
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.DisplayOrientedMeteringPointFactory
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import org.luaj.vm2.LuaTable
import org.luaj.vm2.LuaValue
import org.luaj.vm2.Varargs
import org.luaj.vm2.lib.VarArgFunction
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** settings from config.lua (defaults = the firmware's) */
data class Config(
    val captureW: Int = 2000, val captureH: Int = 1500, val upscale: Int = 2,
    val jpegQuality: Int = 92, val volumeShutter: Boolean = true,
    val previewTop: Float = 0.35f, val baseSat: Float = 1f, val baseCon: Float = 1f,
    val rememberLast: Boolean = true, val keepOriginal: Boolean = false,
)

class MainActivity : ComponentActivity() {
    private lateinit var glView: GLSurfaceView
    private lateinit var renderer: PreviewRenderer
    private lateinit var overlay: Overlay
    private lateinit var lua: LuaHost
    private val main = Handler(Looper.getMainLooper())

    private var camera: Camera? = null
    private var imageCapture: ImageCapture? = null
    private val captureExec = Executors.newSingleThreadExecutor()
    private val saveExec = Executors.newSingleThreadExecutor()
    private val saving = AtomicInteger(0)

    private var config = Config()
    private var looks: List<Look> = emptyList()
    private var filterIdx = 0
    private var wbModes: List<Pair<String, String>> = listOf("ATW" to "auto")   /* label, mode */
    private var wbIdx = 0
    private var firstConfig = true
    /* last look / white balance / exposure, restored at the next start */
    private val prefs by lazy { getSharedPreferences("ethercam", MODE_PRIVATE) }
    private fun remember() {
        if (!config.rememberLast) return
        prefs.edit()
            .putString("look", looks.getOrNull(filterIdx)?.name)
            .putString("wb", wbModes.getOrNull(wbIdx)?.first)
            .putInt("ev", camera?.cameraInfo?.exposureState?.exposureCompensationIndex ?: 0)
            .apply()
    }

    private var shots = 0
    private var shotTime = -10.0
    private var lastUri: Uri? = null
    private var rot = 0                          /* device rotation, degrees */
    private val t0 = SystemClock.elapsedRealtime()
    private fun now() = (SystemClock.elapsedRealtime() - t0) / 1000.0
    private var previewRect = Rect(0, 0, 1, 1)
    private var afState = ""                     /* "" | busy | ok | fail */
    private var afTime = -10.0
    private var afX = 0f; private var afY = 0f

    /* DVX-style menu settings, saved across starts */
    private var detailLevel = 0                  /* -4..4, 0 = prototype option C, -4 = off */
    private var coringLevel = 4                  /* 0..8 (x0.5 in 0-255 units) */
    private var noiseLevel = 0                   /* -4..4: grain x(1 + 0.25 n), -4 = none */
    private var photoHd = true                   /* HD: config capture size; SD: 1640x1232 like the Pi */
    private var chromaLevel = 0                  /* -7..7: saturation x(1 + 0.07 n)  (DVX CHROMA LEVEL) */
    private var contrastLevel = 0                /* -7..7: contrast x(1 + 0.05 n) */
    private var pedLevel = 0                     /* -15..15: black level +0.004 n   (DVX MASTER PED) */
    /** saturation multiplier, contrast multiplier, brightness offset */
    private fun adjust() = floatArrayOf(1f + 0.07f * chromaLevel, 1f + 0.05f * contrastLevel, 0.004f * pedLevel)
    private fun applyLook() {
        if (looks.isEmpty()) return
        val a = adjust()
        renderer.setLook(looks[filterIdx], config.baseSat * a[0], config.baseCon * a[1], a[2])
        renderer.setDetail(detail())
    }

    /* Scene files: every look keeps its own settings, like the DVX's F1-F6.
     * EV, zoom and the white-set measurement stay global (they belong to the
     * light and the shot, not the look). */
    private fun sceneKey(name: String) = "scene_" + name
    private fun saveScene() {
        val name = looks.getOrNull(filterIdx)?.name ?: return
        val v = listOf(detailLevel, coringLevel, noiseLevel, chromaLevel, contrastLevel, pedLevel,
            if (photoHd) 1 else 0, shutterIdx).joinToString(",") + "," + (wbModes.getOrNull(wbIdx)?.first ?: "")
        prefs.edit().putString(sceneKey(name), v).apply()
    }
    /** load the current look's scene file; a look never set up keeps the current values */
    private fun loadScene() {
        val name = looks.getOrNull(filterIdx)?.name ?: return
        val f = prefs.getString(sceneKey(name), null)?.split(",") ?: run { saveScene(); return }
        fun i(k: Int, d: Int) = f.getOrNull(k)?.toIntOrNull() ?: d
        detailLevel = i(0, detailLevel).coerceIn(-4, 4); coringLevel = i(1, coringLevel).coerceIn(0, 8)
        noiseLevel = i(2, noiseLevel).coerceIn(-4, 4); chromaLevel = i(3, 0).coerceIn(-7, 7)
        contrastLevel = i(4, 0).coerceIn(-7, 7); pedLevel = i(5, 0).coerceIn(-15, 15)
        photoHd = i(6, 1) == 1
        f.getOrNull(8)?.let { lab -> wbModes.indexOfFirst { it.first == lab }.let { if (it >= 0) wbIdx = it } }
        val sh = i(7, shutterIdx).coerceIn(0, shutters.size)
        applyLook()
        if (sh != shutterIdx) setShutter(sh) else applyOptions()
    }
    private fun switchLook(i: Int) {
        if (looks.isEmpty()) return
        saveScene()
        filterIdx = Math.floorMod(i, looks.size)
        loadScene(); remember()
    }
    private fun detail() = Detail.fromMenu(detailLevel, coringLevel)
    private fun grainScale() = (1f + 0.25f * noiseLevel).coerceAtLeast(0f)
    private fun captureCfg() = if (photoHd) config else config.copy(captureW = 1640, captureH = 1232)
    private fun saveSettings() = prefs.edit().putInt("detail", detailLevel).putInt("coring", coringLevel)
        .putInt("noise", noiseLevel).putBoolean("hd", photoHd).putFloat("zoom", zoomRatio)
        .putInt("shutter", shutterIdx).apply()

    /* zoom: ratio of the camera's 1x (the main lens); mm = 35 mm equivalent */
    private var zoomRatio = 1f
    private var mainMm = 0f

    /* White balance presets from the camera maker's own tuning: the gains and
     * colour matrix its INCANDESCENT (CIE A, 2856 K) and DAYLIGHT (~5500 K)
     * modes use, read once from the live capture results and cached. Any
     * Kelvin is interpolated between them in mired (1e6/K), gains in log.
     * (The published sensor calibration matrices were tried first: on a
     * Pixel 9a they gave a strong magenta cast — see the 2026-11-30 test.)
     * manual = 5600 K + a measured trim. */
    private var chars: CameraCharacteristics? = null
    private class WbRef(val r: Float, val b: Float, val ccm: FloatArray)
    private var wbInc: WbRef? = null
    private var wbDay: WbRef? = null
    private var wbCal = 0                         /* 0 idle, 1 reading INCANDESCENT, 2 reading DAYLIGHT */
    @Volatile private var lastAwb = -1
    /* lenses: a logical camera (main + ultrawide on a Pixel) switches physical
     * sensor with the zoom; each sensor gets its own presets and white set */
    private var logicalId = ""
    /* which lens: the Pixel reports the same physical id for both, so go by
     * zoom (the ultrawide below 1x). Single-lens cameras: one key. */
    private fun multiLens() = zoomRange().first < 0.99f
    private fun lensKey() = logicalId + when { !multiLens() -> ""; zoomRatio < 0.99f -> "_uw"; else -> "_main" }
    private var curLens = ""
    @Volatile private var lastGains: android.hardware.camera2.params.RggbChannelVector? = null
    @Volatile private var lastCcm: android.hardware.camera2.params.ColorSpaceTransform? = null
    private var mwbTrim = floatArrayOf(1f, 1f, 1f)
    private var wbSet = ""; private var wbSetTime = -10.0         /* "" | busy | ok | ng */
    private var mwbUnset = true                                   /* MWB chosen, white not set since */

    /* shutter: 0 = auto, else 1/shutters[i-1] s with ISO metered by the app */
    private var shutters = listOf(24, 60, 120)
    private var shutterIdx = 0
    private var iso = 100f
    @Volatile private var lastExpNs = 0L                         /* from the live capture results */
    @Volatile private var lastIso = 0
    private fun manualSensor() = chars?.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
        ?.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR) == true
    private fun wbMode() = wbModes.getOrNull(wbIdx)?.second ?: "auto"
    private fun activeTrim() = if (wbMode() == "manual" && !mwbUnset) mwbTrim else floatArrayOf(1f, 1f, 1f)

    private val askPerms = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (hasCamera()) startCamera() else lua.error = "camera permission denied"
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        glView = GLSurfaceView(this).apply { setEGLContextClientVersion(2); preserveEGLContextOnPause = true }
        renderer = PreviewRenderer(glView)
        glView.setRenderer(renderer)
        glView.renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY
        overlay = Overlay(this)
        setContentView(FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(glView); addView(this@MainActivity.overlay)
        })
        detailLevel = prefs.getInt("detail", 0); coringLevel = prefs.getInt("coring", 4)
        noiseLevel = prefs.getInt("noise", 0); photoHd = prefs.getBoolean("hd", true)
        zoomRatio = prefs.getFloat("zoom", 1f)
        shutterIdx = prefs.getInt("shutter", 0)
        /* white set + presets are per lens: loaded once the camera reports which (loadLensWb) */
        renderer.setDetail(detail())
        lua = LuaHost(this, camLib()) { applyConfig(it) }
        lua.reloadIfChanged()
        main.post(meter)
        main.post(object : Runnable {                 /* hot reload */
            override fun run() { lua.reloadIfChanged(); main.postDelayed(this, 1000) }
        })
        orientation.enable()

        val perms = mutableListOf(Manifest.permission.CAMERA)
        if (Build.VERSION.SDK_INT <= 28) perms += Manifest.permission.WRITE_EXTERNAL_STORAGE
        if (perms.all { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }) startCamera()
        else askPerms.launch(perms.toTypedArray())
    }

    override fun onResume() { super.onResume(); glView.onResume(); hideBars() }
    override fun onPause() { glView.onPause(); super.onPause() }
    override fun onDestroy() { orientation.disable(); super.onDestroy() }

    @Suppress("DEPRECATION")
    private fun hideBars() {
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
            window.insetsController?.let {
                it.hide(android.view.WindowInsets.Type.systemBars())
                it.systemBarsBehavior = android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
            return
        }
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
            View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
    }

    private fun hasCamera() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    // ---------- camera ----------
    @androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            try {
                val provider = future.get()
                fun selector(w: Int, h: Int, rule: Int) = ResolutionSelector.Builder()
                    .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                    .setResolutionStrategy(ResolutionStrategy(Size(w, h), rule)).build()
                val pb = Preview.Builder()
                    .setResolutionSelector(selector(1440, 1080, ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER))
                // live exposure readout (and the starting ISO for shutter priority)
                Camera2Interop.Extender(pb).setSessionCaptureCallback(object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
                        result.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let { lastExpNs = it }
                        result.get(CaptureResult.SENSOR_SENSITIVITY)?.let { lastIso = it }
                        lastAwb = result.get(CaptureResult.CONTROL_AWB_MODE) ?: -1
                        lastGains = result.get(CaptureResult.COLOR_CORRECTION_GAINS)
                        lastCcm = result.get(CaptureResult.COLOR_CORRECTION_TRANSFORM)

                        if (result.frameNumber % 60 == 0L)       /* calibration check: what the ISP uses */
                            android.util.Log.i("EtherCam", "frame awb=${result.get(CaptureResult.CONTROL_AWB_MODE)} " +
                                "phys=${if (Build.VERSION.SDK_INT >= 29) result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID) else "-"} zoom=${result.get(CaptureResult.CONTROL_ZOOM_RATIO)} " +
                                "gains=${result.get(CaptureResult.COLOR_CORRECTION_GAINS)} exp=${result.get(CaptureResult.SENSOR_EXPOSURE_TIME)} iso=${result.get(CaptureResult.SENSOR_SENSITIVITY)}")
                    }
                })
                val preview = pb.build()
                preview.setSurfaceProvider(ContextCompat.getMainExecutor(this)) { renderer.provide(it) }
                // ~2x the processing size, so the downscale has detail to average
                val ic = ImageCapture.Builder()
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                    .setResolutionSelector(selector(maxOf(4000, config.captureW * 2), maxOf(3000, config.captureH * 2),
                        ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER))
                    .build()
                provider.unbindAll()
                camera = provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, ic)
                imageCapture = ic
                ic.targetRotation = surfaceRotation(rot)
                mainMm = equivFocal(camera!!)
                loadCalibration(camera!!)
                // restore the last focal length once the camera reports its zoom
                // range (right after binding it isn't known yet, and clamping to
                // an unknown range would reset it to 1x)
                val want = prefs.getFloat("zoom", zoomRatio)
                val zs = camera!!.cameraInfo.zoomState
                zs.observe(this, object : androidx.lifecycle.Observer<androidx.camera.core.ZoomState> {
                    override fun onChanged(value: androidx.camera.core.ZoomState) {
                        zs.removeObserver(this)
                        setZoom(want)
                    }
                })
                applyOptions()
                if (config.rememberLast) {
                    val st = camera!!.cameraInfo.exposureState
                    if (st.isExposureCompensationSupported) camera!!.cameraControl.setExposureCompensationIndex(
                        prefs.getInt("ev", 0).coerceIn(st.exposureCompensationRange.lower, st.exposureCompensationRange.upper))
                }
            } catch (e: Exception) {
                lua.error = "camera start failed:\n$e"
            }
        }, ContextCompat.getMainExecutor(this))
    }

    @androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
    private fun loadCalibration(cam: Camera) {
        try {
            val id = Camera2CameraInfo.from(cam.cameraInfo).cameraId
            val ch = (getSystemService(CAMERA_SERVICE) as CameraManager).getCameraCharacteristics(id)
            chars = ch
            if (!manualSensor()) shutterIdx = 0
            logicalId = id
            // this morning's single-camera reading becomes the main lens's fixed reference
            for (k in listOf("inc", "day")) if (!prefs.contains("wbref_${k}_${id}_main") && prefs.contains("wbref_${k}_$id"))
                prefs.edit().putString("wbref_${k}_${id}_main", prefs.getString("wbref_${k}_$id", "")).apply()
            /* presets + white set load once the zoom is known (setZoom -> onLensMaybeChanged) */
        } catch (e: Exception) { android.util.Log.w("EtherCam", "calibration: $e") }
    }

    /** this lens's presets and white set; reads the presets if never seen */
    private fun loadLensWb() {
        val k = lensKey(); curLens = k
        wbInc = loadRef("inc_$k"); wbDay = loadRef("day_$k")
        mwbUnset = !prefs.contains("mwb_${k}_r")
        mwbTrim = floatArrayOf(prefs.getFloat("mwb_${k}_r", 1f), prefs.getFloat("mwb_${k}_g", 1f), prefs.getFloat("mwb_${k}_b", 1f))
        val missing = (wbInc == null || wbDay == null) && manualPost()
        android.util.Log.i("EtherCam", "lens $k: presets ${if (missing) "reading" else "cached"}, white ${if (mwbUnset) "unset" else "set"}")
        when {
            !missing -> applyOptions()
            k.endsWith("_uw") && loadRef("inc_${logicalId}_main") != null -> calibrateUw()
            else -> readPresets(k)
        }
    }
    private fun onLensMaybeChanged() {
        if (wbCal != 0 || logicalId.isEmpty() || lensKey() == curLens) return
        loadLensWb()
    }

    /** Ultrawide presets relative to the main lens's fixed reference: read both
     * lenses' INCANDESCENT + DAYLIGHT back to back (same light), and scale the
     * main reference by uw/main — the Pixel adapts its presets to the scene,
     * the ratio between the two sensors cancels that out. */
    private fun calibrateUw() {
        if (wbCal != 0) return
        val z0 = zoomRatio
        val uwKey = "${logicalId}_uw"
        val ref = arrayOf(loadRef("inc_${logicalId}_main")!!, loadRef("day_${logicalId}_main")!!)
        val got = arrayOfNulls<WbRef>(4)                      // uw inc, uw day, main inc, main day
        val steps = listOf(
            Triple(1, z0, 0), Triple(2, z0, 1), Triple(1, 1f, 2), Triple(2, 1f, 3))
        fun step(i: Int) {
            if (i == steps.size) {
                if (got.all { it != null }) {
                    fun scale(r: WbRef, a: WbRef, b: WbRef) = WbRef(r.r * a.r / b.r, r.b * a.b / b.b, a.ccm)
                    val inc = scale(ref[0], got[0]!!, got[2]!!); val day = scale(ref[1], got[1]!!, got[3]!!)
                    saveRef("inc_$uwKey", inc); saveRef("day_$uwKey", day)
                    android.util.Log.i("EtherCam", "uw presets: inc=${inc.r},${inc.b} day=${day.r},${day.b} " +
                        "(uw now ${got[0]!!.r},${got[0]!!.b} / ${got[1]!!.r},${got[1]!!.b}; main now ${got[2]!!.r},${got[2]!!.b} / ${got[3]!!.r},${got[3]!!.b})")
                }
                wbCal = 0; setZoom(z0); curLens = ""; onLensMaybeChanged()
                return
            }
            val (cal, z, slot) = steps[i]
            wbCal = cal
            if (Math.abs(zoomRatio - z) > 0.01f) camera?.cameraControl?.setZoomRatio(z)?.also { zoomRatio = z }
            applyOptions()
            main.postDelayed({
                got[slot] = grabPreset(if (cal == 1) CaptureRequest.CONTROL_AWB_MODE_INCANDESCENT else CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT)
                step(i + 1)
            }, 1000)
        }
        step(0)
    }
    private fun grabPreset(mode: Int): WbRef? {
        val g = lastGains; val c = lastCcm
        if (lastAwb != mode || g == null || c == null) return null
        return WbRef(g.red / g.greenEven, g.blue / g.greenEven, FloatArray(9) { c.getElement(it % 3, it / 3).toFloat() })
    }

    private fun manualPost() = chars?.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
        ?.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING) == true
    private fun loadRef(k: String): WbRef? {
        val v = prefs.getString("wbref_$k", null)?.split(",")?.mapNotNull { it.toFloatOrNull() } ?: return null
        return if (v.size == 11) WbRef(v[0], v[1], v.subList(2, 11).toFloatArray()) else null
    }
    private fun saveRef(k: String, w: WbRef) =
        prefs.edit().putString("wbref_$k", (listOf(w.r, w.b) + w.ccm.toList()).joinToString(",")).apply()

    /** read the camera's INCANDESCENT then DAYLIGHT gains + matrix (once per lens) */
    private fun readPresets(id: String) {
        if (wbCal != 0) return
        fun grab(mode: Int): WbRef? {
            val g = lastGains; val c = lastCcm
            if (lastAwb != mode || g == null || c == null) return null
            return WbRef(g.red / g.greenEven, g.blue / g.greenEven,
                FloatArray(9) { c.getElement(it % 3, it / 3).toFloat() })
        }
        wbCal = 1; applyOptions()
        main.postDelayed({
            grab(CaptureRequest.CONTROL_AWB_MODE_INCANDESCENT)?.let { wbInc = it; saveRef("inc_$id", it) }
            wbCal = 2; applyOptions()
            main.postDelayed({
                grab(CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT)?.let { wbDay = it; saveRef("day_$id", it) }
                wbCal = 0; applyOptions()
                curLens = ""; onLensMaybeChanged()               /* lens may have changed meanwhile */
                android.util.Log.i("EtherCam", "wb presets: inc=${wbInc?.let { "${it.r},${it.b}" }} day=${wbDay?.let { "${it.r},${it.b}" }}")
            }, 900)
        }, 900)
    }

    /** gains + matrix for a colour temperature, from the two presets */
    private fun wbFor(kelvin: Double): Pair<android.hardware.camera2.params.RggbChannelVector, android.hardware.camera2.params.ColorSpaceTransform>? {
        val a = wbInc ?: return null; val d = wbDay ?: return null
        val t = ((1e6 / 2856 - 1e6 / kelvin) / (1e6 / 2856 - 1e6 / 5500)).toFloat()   // 0 at A, 1 at daylight
        fun lg(x: Float, y: Float) = Math.exp(Math.log(x.toDouble()) * (1 - t) + Math.log(y.toDouble()) * t).toFloat()
        val gains = android.hardware.camera2.params.RggbChannelVector(lg(a.r, d.r), 1f, 1f, lg(a.b, d.b))
        val ccm = android.hardware.camera2.params.ColorSpaceTransform(Array(9) {
            android.util.Rational(Math.round((a.ccm[it] * (1 - t) + d.ccm[it] * t) * 10000), 10000) })
        return gains to ccm
    }

    /** every camera setting this app controls, in one request: Camera2Interop
     * replaces the whole set on each call */
    @androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
    private fun applyOptions() {
        val cam = camera ?: return
        val b = CaptureRequestOptions.Builder()
        // white balance
        val exact = when {
            wbCal != 0 -> null
            wbMode() == "3200" -> wbFor(3200.0)
            wbMode() == "5600" || wbMode() == "manual" -> wbFor(5600.0)
            else -> null
        }
        when {
            wbCal == 1 -> b.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_INCANDESCENT)
            wbCal == 2 -> b.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT)
            exact != null -> {
                b.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_OFF)
                b.setCaptureRequestOption(CaptureRequest.COLOR_CORRECTION_MODE, CaptureRequest.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)
                b.setCaptureRequestOption(CaptureRequest.COLOR_CORRECTION_GAINS, exact.first)
                b.setCaptureRequestOption(CaptureRequest.COLOR_CORRECTION_TRANSFORM, exact.second)
            }
            else -> b.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_MODE, awbMode(wbMode()))
        }
        renderer.trim = activeTrim()
        // exposure: shutter priority with the app's own ISO
        if (shutterIdx > 0 && manualSensor()) {
            val exp = 1_000_000_000L / shutters[shutterIdx - 1]
            b.setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            b.setCaptureRequestOption(CaptureRequest.SENSOR_EXPOSURE_TIME, exp)
            b.setCaptureRequestOption(CaptureRequest.SENSOR_SENSITIVITY, Math.round(iso))
            b.setCaptureRequestOption(CaptureRequest.SENSOR_FRAME_DURATION, maxOf(exp, 33_333_333L))
        }
        Camera2CameraControl.from(cam.cameraControl).setCaptureRequestOptions(b.build())
    }

    private fun isoRange(): Pair<Float, Float> = chars?.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
        ?.let { it.lower.toFloat() to it.upper.toFloat() } ?: (50f to 3200f)

    private fun setShutter(i: Int) {
        if (!manualSensor()) return
        val n = i.coerceIn(0, shutters.size)
        if (n > 0) {   // start from what auto exposure was using: same brightness
            val exp = 1e9 / shutters[n - 1]
            val curExp = if (shutterIdx > 0) 1e9 / shutters[shutterIdx - 1] else lastExpNs.toDouble()
            val curIso = if (shutterIdx > 0) iso.toDouble() else lastIso.toDouble()
            if (curExp > 0 && curIso > 0) iso = (curIso * curExp / exp).toFloat()
            val (lo, hi) = isoRange(); iso = iso.coerceIn(lo, hi)
        }
        shutterIdx = n
        applyOptions(); saveSettings()
    }

    /** shutter priority: keep the picture at mid grey (+ the EV dial) by ISO */
    private val meter = object : Runnable {
        override fun run() {
            main.postDelayed(this, 300)
            if (shutterIdx == 0 || camera == null) return
            renderer.measure(0.1f, 0.1f, 0.9f, 0.9f) { rgb ->
                val luma = 0.299f * rgb[0] + 0.587f * rgb[1] + 0.114f * rgb[2]
                val lin = Math.pow(luma.coerceAtLeast(0.005f).toDouble(), 2.2)
                val st = camera?.cameraInfo?.exposureState
                val ev = if (st != null && st.isExposureCompensationSupported)
                    st.exposureCompensationIndex * st.exposureCompensationStep.toDouble() else 0.0
                val target = 0.18 * Math.pow(2.0, ev)
                val (lo, hi) = isoRange()
                val next = (iso * Math.pow(target / lin, 0.6)).toFloat().coerceIn(lo, hi)
                if (Math.abs(next - iso) / iso > 0.04f) { iso = next; applyOptions() }
            }
        }
    }

    /** manual white balance: make the centre of the picture neutral */
    private fun whiteSet() {
        if (wbMode() != "manual") return
        wbSet = "busy"; wbSetTime = now()
        renderer.measure(0.42f, 0.42f, 0.58f, 0.58f) { c ->   // raw camera picture, before any trim
            val mx = c.max(); val mn = c.min()
            if (mx < 0.08f || mn > 0.97f || mn <= 0f) { wbSet = "ng"; wbSetTime = now(); return@measure }
            val y = 0.299f * c[0] + 0.587f * c[1] + 0.114f * c[2]
            val g = FloatArray(3) { y / c[it] }
            val top = g.max(); for (k in 0..2) g[k] /= top          // never above 1: no clipping
            mwbTrim = g; mwbUnset = false
            val k = lensKey()
            prefs.edit().putFloat("mwb_${k}_r", g[0]).putFloat("mwb_${k}_g", g[1]).putFloat("mwb_${k}_b", g[2]).apply()
            renderer.trim = activeTrim()
            wbSet = "ok"; wbSetTime = now(); mwbUnset = false
            android.util.Log.i("EtherCam", "white set: centre ${c.toList()} -> trim ${g.toList()}")
        }
    }

    /** 35 mm-equivalent focal length of the camera at 1x (diagonal method) */
    @androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
    private fun equivFocal(cam: Camera): Float = try {
        val ci = Camera2CameraInfo.from(cam.cameraInfo)
        val f = ci.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()
        val sz = ci.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        if (f == null || sz == null) 0f
        else (f * 43.27f / Math.hypot(sz.width.toDouble(), sz.height.toDouble()).toFloat()).also {
            android.util.Log.i("EtherCam", "lens f=${f}mm sensor=${sz} -> ${it}mm equiv; zoom ${zoomRange()}")
        }
    } catch (e: Exception) { 0f }

    private fun zoomRange(): Pair<Float, Float> {
        val z = camera?.cameraInfo?.zoomState?.value ?: return 1f to 1f
        return z.minZoomRatio to z.maxZoomRatio
    }
    private fun setZoom(r: Float) {
        val cam = camera ?: return
        if (cam.cameraInfo.zoomState.value == null) return        /* range not known yet */
        val (lo, hi) = zoomRange()
        zoomRatio = r.coerceIn(lo, hi)
        cam.cameraControl.setZoomRatio(zoomRatio)
        onLensMaybeChanged()
    }

    private fun shutter() {
        val ic = imageCapture ?: return
        if (saving.get() >= 3 || looks.isEmpty()) return       /* don't pile up */
        saving.incrementAndGet(); shotTime = now()
        val look = looks[filterIdx]; val cfg = captureCfg(); val det = detail(); val gs = grainScale()
        val trim = activeTrim(); val adj = adjust()
        ic.takePicture(captureExec, object : ImageCapture.OnImageCapturedCallback() {
            override fun onCaptureSuccess(image: ImageProxy) {
                val buf = image.planes[0].buffer
                val bytes = ByteArray(buf.remaining()); buf.get(bytes)
                val rotDeg = image.imageInfo.rotationDegrees
                image.close()
                saveExec.execute {
                    try {
                        Stills.process(this@MainActivity, bytes, rotDeg, look, cfg, det, gs, trim, adj) { uri ->
                            main.post { lastUri = uri; shots++ }
                        }
                    } catch (e: Throwable) {
                        main.post { lua.error = "photo not saved:\n$e" }
                    } finally { saving.decrementAndGet() }
                }
            }
            override fun onError(e: ImageCaptureException) {
                saving.decrementAndGet()
                main.post { lua.error = "capture failed:\n${e.message}" }
            }
        })
    }

    /** focus + meter on a screen point (null: preview centre) */
    @Suppress("DEPRECATION")
    private fun focus(x: Float?, y: Float?) {
        val cam = camera ?: return
        val r = previewRect
        val px = (x ?: r.exactCenterX()).coerceIn(r.left.toFloat(), r.right.toFloat())
        val py = (y ?: r.exactCenterY()).coerceIn(r.top.toFloat(), r.bottom.toFloat())
        val factory = DisplayOrientedMeteringPointFactory(windowManager.defaultDisplay, cam.cameraInfo,
            r.width().toFloat(), r.height().toFloat())
        val action = FocusMeteringAction.Builder(factory.createPoint(px - r.left, py - r.top),
            FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE)
            .setAutoCancelDuration(5, java.util.concurrent.TimeUnit.SECONDS).build()
        afX = px; afY = py; afTime = now()
        if (!cam.cameraInfo.isFocusMeteringSupported(action)) { afState = "fail"; return }
        afState = "busy"
        val f = cam.cameraControl.startFocusAndMetering(action)
        f.addListener({
            afState = try { if (f.get().isFocusSuccessful) "ok" else "fail" } catch (_: Exception) { "fail" }
            afTime = now()
        }, ContextCompat.getMainExecutor(this))
    }

    private fun viewLast() {
        val uri = lastUri ?: return
        try {
            startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "image/jpeg")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        } catch (e: Exception) { toast("no app to show photos") }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    // device orientation: photos come out the way the phone is held
    private val orientation by lazy {
        object : OrientationEventListener(this) {
            override fun onOrientationChanged(o: Int) {
                if (o == ORIENTATION_UNKNOWN) return
                val r = when (o) { in 45..134 -> 90; in 135..224 -> 180; in 225..314 -> 270; else -> 0 }
                if (r != rot) { rot = r; imageCapture?.targetRotation = surfaceRotation(r) }
            }
        }
    }
    private fun surfaceRotation(deg: Int) = when (deg) {
        90 -> android.view.Surface.ROTATION_270; 180 -> android.view.Surface.ROTATION_180
        270 -> android.view.Surface.ROTATION_90; else -> android.view.Surface.ROTATION_0
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (config.volumeShutter && (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_UP)) {
            if (event?.repeatCount == 0) shutter()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    // ---------- config.lua ----------
    private fun applyConfig(cfg: LuaValue) {
        fun num(k: String, d: Double) = cfg.get(k).let { if (it.isnumber()) it.todouble() else d }
        val base = cfg.get("base")
        fun bnum(k: String) = if (base.istable() && base.get(k).isnumber()) base.get(k).todouble().toFloat() else 1f
        val c = Config(
            captureW = num("capture_width", 1640.0).toInt().coerceIn(160, 8000),
            captureH = num("capture_height", 1232.0).toInt().coerceIn(120, 6000),
            upscale = if (num("upscale", 2.0).toInt() == 2) 2 else 1,
            jpegQuality = num("jpeg_quality", 92.0).toInt().coerceIn(30, 100),
            volumeShutter = cfg.get("volume_shutter").optboolean(true),
            previewTop = num("preview_top", 0.35).toFloat().coerceIn(0f, 1f),
            baseSat = bnum("sat"), baseCon = bnum("con"),
            rememberLast = cfg.get("remember_last").optboolean(true),
            keepOriginal = cfg.get("keep_original").optboolean(false),
        )
        val ft = cfg.get("filters")
        val newLooks = (1..ft.length()).map { Look.fromLua(ft.get(it)) }
        if (newLooks.isEmpty()) throw IllegalArgumentException("config.lua: filters is empty")
        val wt = cfg.get("white_balance")
        val newWb = (1..wt.length()).map {
            val e = wt.get(it)
            e.get("label").optjstring("?") to e.get("mode").optjstring("auto")
        }.ifEmpty { listOf("ATW" to "auto") }
        val sh = cfg.get("shutters")
        if (sh.istable()) shutters = (1..sh.length()).map { sh.get(it).toint() }.filter { it > 0 }
        shutterIdx = shutterIdx.coerceIn(0, shutters.size)

        val sizeChanged = c.captureW != config.captureW || c.captureH != config.captureH
        val oldName = looks.getOrNull(filterIdx)?.name
        config = c; looks = newLooks; wbModes = newWb
        val wasFirst = firstConfig
        if (firstConfig) {
            filterIdx = (num("default_filter", 1.0).toInt() - 1).coerceIn(0, looks.size - 1)
            wbIdx = (num("default_wb", 1.0).toInt() - 1).coerceIn(0, wbModes.size - 1)
            if (c.rememberLast) {                     /* last session's, if still in the lists */
                looks.indexOfFirst { it.name == prefs.getString("look", null) }.let { if (it >= 0) filterIdx = it }
                wbModes.indexOfFirst { it.first == prefs.getString("wb", null) }.let { if (it >= 0) wbIdx = it }
            }
            firstConfig = false
        } else {
            filterIdx = looks.indexOfFirst { it.name == oldName }.takeIf { it >= 0 } ?: filterIdx.coerceIn(0, looks.size - 1)
            wbIdx = wbIdx.coerceIn(0, wbModes.size - 1)
            if (sizeChanged && hasCamera()) startCamera()
        }
        if (wasFirst) loadScene() else applyLook()
        applyOptions()
        overlay.requestLayout()
    }

    private fun awbMode(s: String) = when (s) {
        "3200" -> CaptureRequest.CONTROL_AWB_MODE_INCANDESCENT      /* fallbacks without the presets */
        "5600", "manual" -> CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT
        "daylight" -> CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT
        "cloudy" -> CaptureRequest.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT
        "shade" -> CaptureRequest.CONTROL_AWB_MODE_SHADE
        "twilight" -> CaptureRequest.CONTROL_AWB_MODE_TWILIGHT
        "fluorescent" -> CaptureRequest.CONTROL_AWB_MODE_FLUORESCENT
        "warm_fluorescent" -> CaptureRequest.CONTROL_AWB_MODE_WARM_FLUORESCENT
        "incandescent" -> CaptureRequest.CONTROL_AWB_MODE_INCANDESCENT
        else -> CaptureRequest.CONTROL_AWB_MODE_AUTO
    }

    // ---------- the cam.* API for ui.lua ----------
    private fun fn(body: (Varargs) -> Unit) = object : VarArgFunction() {
        override fun invoke(a: Varargs): Varargs { body(a); return LuaValue.NONE }
    }
    private fun camLib(): LuaTable = LuaTable().apply {
        set("shutter", fn { shutter() })
        set("filter", fn { a -> switchLook(filterIdx + a.arg(1).optint(1)) })
        set("set_filter", fn { a -> val i = a.arg(1).optint(1) - 1; if (i in looks.indices) switchLook(i) })
        set("wb", fn { a ->
            wbIdx = Math.floorMod(wbIdx + a.arg(1).optint(1), wbModes.size)
            if (wbMode() == "manual") {                       /* a preset change: white must be set again, every lens */
                mwbUnset = true
                val e = prefs.edit(); prefs.all.keys.filter { it.startsWith("mwb_") }.forEach { e.remove(it) }; e.apply()
            }
            applyOptions(); remember(); saveScene() })
        set("white_set", fn { whiteSet() })
        set("view_last", fn { viewLast() })
        // scene file settings (saved per look): cam.setting(name, value)
        set("setting", fn { a ->
            when (a.arg(1).optjstring("")) {
                "detail" -> detailLevel = a.arg(2).optint(0).coerceIn(-4, 4)
                "coring" -> coringLevel = a.arg(2).optint(4).coerceIn(0, 8)
                "noise" -> noiseLevel = a.arg(2).optint(0).coerceIn(-4, 4)
                "chroma" -> chromaLevel = a.arg(2).optint(0).coerceIn(-7, 7)
                "contrast" -> contrastLevel = a.arg(2).optint(0).coerceIn(-7, 7)
                "ped" -> pedLevel = a.arg(2).optint(0).coerceIn(-15, 15)
                "photo" -> photoHd = a.arg(2).optjstring("HD") != "SD"
                "shutter" -> { setShutter(a.arg(2).optint(0)); saveScene(); return@fn }
            }
            applyLook(); saveSettings(); saveScene() })
        set("zoom", fn { a -> setZoom(a.arg(1).optdouble(1.0).toFloat()); saveSettings() })
        set("set_ev", fn { a ->            // exposure compensation, in steps (s.ev_step EV each)
            camera?.let { cam ->
                val st = cam.cameraInfo.exposureState
                if (st.isExposureCompensationSupported) {
                    val r = st.exposureCompensationRange
                    val i = a.arg(1).optint(0).coerceIn(r.lower, r.upper)
                    if (i != st.exposureCompensationIndex) {
                        cam.cameraControl.setExposureCompensationIndex(i)
                        if (config.rememberLast) prefs.edit().putInt("ev", i).apply()
                    }
                }
            } })
        set("focus", fn { a ->
            if (a.arg(1).isnumber()) focus(a.arg(1).tofloat(), a.arg(2).tofloat()) else focus(null, null) })
        set("toast", fn { a -> toast(a.arg(1).optjstring("")) })
        set("reset_scripts", fn { lua.resetScripts() })
    }

    private fun state(w: Int, h: Int): LuaTable = LuaTable().apply {
        set("w", w.toDouble()); set("h", h.toDouble())
        set("preview", LuaTable().apply {
            set("x", previewRect.left.toDouble()); set("y", previewRect.top.toDouble())
            set("w", previewRect.width().toDouble()); set("h", previewRect.height().toDouble())
        })
        set("filter", looks.getOrNull(filterIdx)?.name ?: "")
        set("filter_index", (filterIdx + 1).toDouble()); set("filter_count", looks.size.toDouble())
        set("filters", LuaTable().apply { looks.forEachIndexed { i, l -> set(i + 1, l.name) } })
        set("wb", wbModes.getOrNull(wbIdx)?.first ?: "")
        set("saving", saving.get().toDouble()); set("shots", shots.toDouble())
        set("has_photo", LuaValue.valueOf(lastUri != null))
        set("time", now()); set("shot_time", shotTime); set("rot", rot.toDouble())
        camera?.cameraInfo?.exposureState?.let { st ->
            val ok = st.isExposureCompensationSupported
            set("ev", (if (ok) st.exposureCompensationIndex else 0).toDouble())
            set("ev_min", (if (ok) st.exposureCompensationRange.lower else 0).toDouble())
            set("ev_max", (if (ok) st.exposureCompensationRange.upper else 0).toDouble())
            set("ev_step", if (ok) st.exposureCompensationStep.toDouble() else 0.0)
        } ?: run { set("ev", 0.0); set("ev_min", 0.0); set("ev_max", 0.0); set("ev_step", 0.0) }
        set("settings", LuaTable().apply {
            set("detail", detailLevel.toDouble()); set("coring", coringLevel.toDouble())
            set("noise", noiseLevel.toDouble()); set("photo", if (photoHd) "HD" else "SD")
            set("chroma", chromaLevel.toDouble()); set("contrast", contrastLevel.toDouble()); set("ped", pedLevel.toDouble())
            val c = captureCfg(); set("photo_w", (c.captureW * c.upscale).toDouble()); set("photo_h", (c.captureH * c.upscale).toDouble())
        })
        val (zlo, zhi) = zoomRange()
        set("zoom", zoomRatio.toDouble()); set("zoom_min", zlo.toDouble()); set("zoom_max", zhi.toDouble())
        set("mm_main", mainMm.toDouble()); set("mm", (mainMm * zoomRatio).toDouble())
        set("wb_mode", wbMode()); set("wb_set", wbSet); set("wb_set_time", wbSetTime)
        set("wb_unset", LuaValue.valueOf(mwbUnset))
        set("lens", if (curLens.endsWith("_uw")) "UW" else "MAIN")
        set("wb_exact", LuaValue.valueOf(wbInc != null && wbDay != null))
        set("wb_cal", LuaValue.valueOf(wbCal != 0))
        set("shutter", if (shutterIdx == 0) "AUTO" else "1/" + shutters[shutterIdx - 1])
        set("shutter_index", shutterIdx.toDouble()); set("shutter_count", shutters.size.toDouble())
        set("shutter_ok", LuaValue.valueOf(manualSensor()))
        val expNs = if (shutterIdx > 0) 1_000_000_000L / shutters[shutterIdx - 1] else lastExpNs
        set("exp_den", if (expNs > 0) Math.round(1e9 / expNs).toDouble() else 0.0)
        set("iso", (if (shutterIdx > 0) Math.round(iso) else lastIso).toDouble())
        set("af", afState); set("af_time", afTime); set("af_x", afX.toDouble()); set("af_y", afY.toDouble())
    }

    /** transparent layer over the preview: ui.lua draws here, touches go to it */
    private inner class Overlay(ctx: Context) : View(ctx) {
        private val errPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            super.onLayout(changed, l, t, r, b)
            val w = width; val h = height
            if (w == 0 || h == 0) return
            var pw = w; var ph = w * 4 / 3                     /* 4:3 frame, portrait */
            if (ph > h) { ph = h; pw = h * 3 / 4 }
            val top = ((h - ph) * config.previewTop).toInt()
            previewRect = Rect((w - pw) / 2, top, (w - pw) / 2 + pw, top + ph)
            renderer.rect = previewRect
            glView.requestRender()
        }
        override fun onDraw(c: Canvas) {
            lua.draw(c, state(width, height))
            lua.error?.let { drawError(c, it) }
            postInvalidateOnAnimation()
        }
        private fun drawError(c: Canvas, msg: String) {
            val s = width / 32f
            errPaint.textSize = s; errPaint.typeface = android.graphics.Typeface.MONOSPACE
            val maxChars = (width / (s * 0.62f)).toInt().coerceAtLeast(10)
            val lines = msg.lines().flatMap { it.chunked(maxChars) }.take(12)
            val boxH = s * 1.3f * lines.size + s
            errPaint.color = 0xE0400000.toInt()
            c.drawRect(0f, height - boxH, width.toFloat(), height.toFloat(), errPaint)
            errPaint.color = Color.WHITE
            lines.forEachIndexed { i, l -> c.drawText(l, s / 2, height - boxH + s * 1.3f * (i + 1), errPaint) }
        }
        private var downX = 0f; private var downY = 0f; private var downT = 0.0
        private var pinching = false
        private val pinch = ScaleGestureDetector(ctx, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean { setZoom(zoomRatio * d.scaleFactor); return true }
            override fun onScaleEnd(d: ScaleGestureDetector) { saveSettings() }
        })
        override fun onTouchEvent(e: MotionEvent): Boolean {
            pinch.onTouchEvent(e)
            if (e.actionMasked == MotionEvent.ACTION_DOWN) pinching = false
            if (e.pointerCount > 1 || pinch.isInProgress) {
                if (!pinching) {
                    pinching = true
                    lua.touch(LuaTable().apply { set("type", "cancel"); set("x", e.x.toDouble()); set("y", e.y.toDouble())
                        set("dx", 0.0); set("dy", 0.0); set("dt", 0.0) })
                }
                return true
            }
            if (pinching) return true                 /* the rest of a pinch gesture */
            val type = when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { downX = e.x; downY = e.y; downT = now(); "down" }
                MotionEvent.ACTION_MOVE -> "move"
                MotionEvent.ACTION_UP -> "up"
                MotionEvent.ACTION_CANCEL -> "cancel"
                else -> return true
            }
            if (type == "down" && lua.error != null && e.y > height * 0.75f) { lua.error = null; return true }
            lua.touch(LuaTable().apply {
                set("type", type); set("x", e.x.toDouble()); set("y", e.y.toDouble())
                set("dx", (e.x - downX).toDouble()); set("dy", (e.y - downY).toDouble())
                set("dt", now() - downT)
            })
            return true
        }
    }
}
