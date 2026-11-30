package com.ethercam.app

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The EtherCam still pipeline, as the firmware does it: a small capture
 * (default 1640x1232, the Pi's binned size), the look at that size, then a
 * 2x upscale with grain added at the output size — finer than the image
 * detail, the upscaled-SD-video look.
 */
object Stills {
    fun process(ctx: Context, jpeg: ByteArray, rotDeg: Int, look: Look, cfg: Config,
                detail: Detail, grainScale: Float, trim: FloatArray, adj: FloatArray, onSaved: (Uri?) -> Unit) {
        // decode near the target size (power-of-2 subsampling is free in the decoder)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
        val rawLandscape = bounds.outWidth >= bounds.outHeight
        val tw = if (rawLandscape) cfg.captureW else cfg.captureH   // target, sensor orientation
        val th = if (rawLandscape) cfg.captureH else cfg.captureW
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= tw && bounds.outHeight / (sample * 2) >= th) sample *= 2
        val raw = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size,
            BitmapFactory.Options().apply { inSampleSize = sample })
            ?: throw IllegalStateException("JPEG decode failed")

        // centre crop to the target's aspect, scale to it, turn upright
        val ta = tw.toFloat() / th
        var cw = raw.width; var ch = raw.height
        if (cw.toFloat() / ch > ta) cw = (ch * ta).toInt() else ch = (cw / ta).toInt()
        val m = Matrix()
        m.postScale(tw.toFloat() / cw, th.toFloat() / ch)
        m.postRotate(rotDeg.toFloat())
        val small = Bitmap.createBitmap(raw, (raw.width - cw) / 2, (raw.height - ch) / 2, cw, ch, m, true)
        if (small !== raw) raw.recycle()

        val w = small.width; val h = small.height
        val px = IntArray(w * h)
        small.getPixels(px, 0, w, 0, 0, w, h)
        small.recycle()
        LookMath.apply(px, look, cfg.baseSat * adj[0], cfg.baseCon * adj[1], trim, adj[2])   /* + scene file chroma/contrast/ped */
        LookMath.detail(px, w, h, detail)                 /* camcorder detail, before the upscale */

        val noise = Noise(Math.round(look.grain * grainScale).coerceIn(0, 60), look.video)
        val out: Bitmap
        if (cfg.upscale == 2) {
            val ow = 2 * w; val oh = 2 * h
            out = Bitmap.createBitmap(ow, oh, Bitmap.Config.ARGB_8888)
            val band = 32
            val buf = IntArray(ow * band)
            var y0 = 0
            while (y0 < oh) {
                val rows = minOf(band, oh - y0)
                for (k in 0 until rows) {
                    LookMath.upscaleRow(px, w, h, y0 + k, buf, k * ow)
                    noise.applyRow(buf, k * ow, ow, y0 + k)
                }
                out.setPixels(buf, 0, ow, 0, y0, ow, rows)
                y0 += rows
            }
        } else {
            for (y in 0 until h) noise.applyRow(px, y * w, w, y)
            out = Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
        }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        save(ctx, "ETHR_$stamp.jpg", { bmp -> out.compress(Bitmap.CompressFormat.JPEG, cfg.jpegQuality, bmp) }, onSaved)
        out.recycle()
        // the phone's own JPEG, untouched (config keep_original: calibration, tests)
        if (cfg.keepOriginal) save(ctx, "ETHR_${stamp}_orig.jpg", { it.write(jpeg) }, {})
    }

    /** into Pictures/EtherCam[/sub] */
    fun save(ctx: Context, name: String, write: (java.io.OutputStream) -> Unit, onSaved: (Uri?) -> Unit, sub: String? = null) {
        if (Build.VERSION.SDK_INT >= 29) {
            val cr = ctx.contentResolver
            val v = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, name)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/EtherCam" + (sub?.let { "/$it" } ?: ""))
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val uri = cr.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v)
                ?: throw IllegalStateException("MediaStore insert failed")
            cr.openOutputStream(uri)!!.use { write(it) }
            v.clear(); v.put(MediaStore.Images.Media.IS_PENDING, 0)
            cr.update(uri, v, null, null)
            onSaved(uri)
        } else {
            @Suppress("DEPRECATION")
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "EtherCam" + (sub?.let { "/$it" } ?: ""))
            dir.mkdirs()
            val f = File(dir, name)
            FileOutputStream(f).use { write(it) }
            // the scanner hands back a content:// uri (file:// can't be shared on 7+)
            MediaScannerConnection.scanFile(ctx, arrayOf(f.path), arrayOf("image/jpeg")) { _, uri -> onSaved(uri) }
        }
    }
}
