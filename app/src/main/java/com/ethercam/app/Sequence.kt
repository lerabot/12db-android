package com.ethercam.app

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * A burst while the red button is held: the preview renderer hands over
 * frames that already have the look (WB trim, sat/con, LUT, detail) and the
 * stills' grain (made at 2x and averaged, fresh every frame) at `fps`. They become
 * either numbered JPEGs in Pictures/EtherCam/SEQ_<stamp>/ or one H.264 MP4
 * in Pictures/EtherCam/ (next to the photos) that plays at the capture rate.
 */
class Sequence(
    private val ctx: Context,
    val video: Boolean,
    val fps: Int,
    override val w: Int, override val h: Int, override val turns: Int,
    private val hint: Int,                      /* video: player turns it this much clockwise */
    override val grain: Int, override val grainVideo: Boolean,
    private val jpegQuality: Int,
) : PreviewRenderer.FrameGrab {
    val stamp: String = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
    val frames = AtomicInteger()                /* written */
    val dropped = AtomicInteger()               /* skipped: the savers were behind */
    @Volatile var firstUri: Uri? = null
    private val workNs = java.util.concurrent.atomic.AtomicLong()

    private val periodNs = 1_000_000_000L / fps
    private var nextNs = 0L; private var lastTs = 0L; private var startTs = 0L
    @Volatile private var stopped = false
    private val free = ArrayBlockingQueue<ByteBuffer>(MAX_BUFFERS)
    private var allocated = 0
    private val index = AtomicInteger()
    private val inFlight = AtomicInteger()      /* grabbed, not yet written */
    /* the heavy part (readback -> pixels, grain, JPEG or YUV) runs in
     * parallel; the encoder then takes the frames in order on one thread */
    private val work: ExecutorService = Executors.newFixedThreadPool(3)
    private val order: ExecutorService = Executors.newSingleThreadExecutor()
    private var avc: Avc? = null
    private val tmp = File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "seq_$stamp.mp4")

    init {    /* open the encoder now: the first frame shouldn't wait for it */
        Thread { Noise.table(grain) }.start()                    /* the GL thread will want it */
        repeat(3) { work.execute { if (video) toYuv(IntArray(w * h), w, h) else toArgbWarm() } }   /* JIT warm-up */
        if (video) order.execute {
            try { avc = Avc(tmp, w, h, fps, hint) } catch (e: Exception) { Log.w("EtherCam", "encoder: $e") }
        }
    }

    // ---- called on the GL thread ----
    override fun due(tsNs: Long): Boolean {
        if (stopped || tsNs <= lastTs) return false
        lastTs = tsNs
        if (nextNs == 0L) { nextNs = tsNs; startTs = tsNs }
        if (tsNs < nextNs - 8_000_000L) return false            /* a camera frame of slack */
        nextNs += periodNs
        if (nextNs < tsNs) nextNs = tsNs + periodNs            /* fell behind: don't burst */
        return true
    }

    override fun buffer(): ByteBuffer? {
        if (inFlight.get() >= MAX_IN_FLIGHT) { dropped.incrementAndGet(); return null }
        free.poll()?.let { return it }
        if (allocated < MAX_BUFFERS) { allocated++; return ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder()) }
        dropped.incrementAndGet(); return null
    }

    private val lock = Any()
    override fun frame(buf: ByteBuffer, tsNs: Long) {
        synchronized(lock) {
            /* stop() may have shut the workers since due() said yes: skip */
            if (stopped) { free.offer(buf); return }
            try { submit(buf, tsNs) } catch (e: java.util.concurrent.RejectedExecutionException) { free.offer(buf) }
        }
    }
    private fun submit(buf: ByteBuffer, tsNs: Long) {
        val n = index.incrementAndGet()
        val ptsUs = (tsNs - startTs) / 1000
        inFlight.incrementAndGet()
        val t0 = System.nanoTime()
        fun done(ok: Boolean) {
            if (ok) { frames.incrementAndGet(); workNs.addAndGet(System.nanoTime() - t0) }
            inFlight.decrementAndGet()
        }
        /* pixels (the grain is already in, from the GPU); the readback
         * buffer is free again right after */
        fun pixels(): IntArray = try { toArgb(buf) } finally { free.offer(buf) }
        if (!video) {
            work.execute {
                try {
                    val bmp = Bitmap.createBitmap(pixels(), w, h, Bitmap.Config.ARGB_8888)
                    Stills.save(ctx, "ETHR_${stamp}_%04d.jpg".format(n),
                        { bmp.compress(Bitmap.CompressFormat.JPEG, jpegQuality, it) },
                        { uri -> if (n == 1) firstUri = uri }, sub = "SEQ_$stamp")
                    bmp.recycle()
                    done(true)
                } catch (e: Exception) { Log.w("EtherCam", "sequence frame $n: $e"); done(false) }
            }
            return
        }
        val yuv = work.submit<Yuv> { toYuv(pixels(), w, h) }
        order.execute {
            try {
                val f = yuv.get()
                avc?.encode(f, ptsUs) ?: throw IllegalStateException("no encoder")
                done(true)
            } catch (e: Exception) { Log.w("EtherCam", "sequence frame $n: $e"); done(false) }
        }
    }

    /** stop grabbing; finish writing in the background, then onDone (any thread) */
    fun stop(onDone: (Sequence) -> Unit) {
        synchronized(lock) { stopped = true; work.shutdown() }    /* no frame() gets in after this */
        Thread {
            work.awaitTermination(2, TimeUnit.MINUTES)
            order.shutdown(); order.awaitTermination(2, TimeUnit.MINUTES)
            if (video) {
                try {
                    avc?.finish()
                    if (avc != null) firstUri = publishVideo("ETHR_$stamp.mp4")
                } catch (e: Exception) { Log.w("EtherCam", "sequence video: $e") }
                tmp.delete()
            }
            Log.i("EtherCam", "sequence $stamp: ${frames.get()} frames, ${dropped.get()} dropped, " +
                "${if (video) "video" else "photos"} ${w}x$h @ $fps fps, " +
                "${if (frames.get() > 0) workNs.get() / frames.get() / 1_000_000 else 0} ms/frame latency")
            onDone(this)
        }.start()
    }

    private fun toArgbWarm() {
        val b = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder()); toArgb(b)
    }

    /* GL readback (RGBA bytes, bottom row first) -> ARGB ints, top row first */
    private fun toArgb(buf: ByteBuffer): IntArray {
        buf.position(0)
        val ib = buf.asIntBuffer()
        val px = IntArray(w * h); val row = IntArray(w)
        for (y in 0 until h) {
            ib.position((h - 1 - y) * w); ib.get(row)
            val o = y * w
            for (x in 0 until w) {
                val v = row[x]                                   /* little-endian: A B G R */
                px[o + x] = (v and 0xFF00FF00.toInt()) or ((v and 0xFF) shl 16) or ((v ushr 16) and 0xFF)
            }
        }
        return px
    }

    private fun publishVideo(name: String): Uri? {
        if (!tmp.exists() || tmp.length() == 0L) return null
        if (Build.VERSION.SDK_INT >= 29) {
            val cr = ctx.contentResolver
            val v = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, name)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, "Pictures/EtherCam")   /* with the photos */
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val uri = cr.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, v) ?: return null
            cr.openOutputStream(uri)!!.use { out -> tmp.inputStream().use { it.copyTo(out) } }
            v.clear(); v.put(MediaStore.Video.Media.IS_PENDING, 0)
            cr.update(uri, v, null, null)
            return uri
        }
        @Suppress("DEPRECATION")
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "EtherCam")
        dir.mkdirs()
        val f = File(dir, name)
        tmp.copyTo(f, overwrite = true)
        var uri: Uri? = null
        val done = java.util.concurrent.CountDownLatch(1)
        MediaScannerConnection.scanFile(ctx, arrayOf(f.path), arrayOf("video/mp4")) { _, u -> uri = u; done.countDown() }
        done.await(5, TimeUnit.SECONDS)
        return uri
    }

    /** H.264 into an MP4, frames fed as YUV 4:2:0 (BT.709, limited range) */
    private class Avc(file: File, val w: Int, val h: Int, fps: Int, hint: Int) {
        private val codec = MediaCodec.createEncoderByType(MIME)
        private val muxer = MediaMuxer(file.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        private val info = MediaCodec.BufferInfo()
        private var track = -1; private var started = false; private var lastPts = 0L

        init {
            val f = MediaFormat.createVideoFormat(MIME, w, h)
            f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            /* grain is expensive to encode: ~1 bit per pixel (24p 1920x1440: 60 Mbps) */
            f.setInteger(MediaFormat.KEY_BIT_RATE, (w.toLong() * h * fps).coerceIn(8_000_000L, 60_000_000L).toInt())
            f.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh)
            f.setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel51)
            f.setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            if (Build.VERSION.SDK_INT >= 24) {
                f.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
                f.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
                f.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
            }
            codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            muxer.setOrientationHint(hint)
        }

        fun encode(f: Yuv, ptsUs: Long) {
            val i = codec.dequeueInputBuffer(500_000)
            if (i < 0) { Log.w("EtherCam", "encoder busy: frame dropped"); drain(false); return }
            fill(codec.getInputImage(i)!!, f)
            codec.queueInputBuffer(i, 0, w * h * 3 / 2, ptsUs, 0)
            lastPts = ptsUs
            drain(false)
        }

        fun finish() {
            try {
                val i = codec.dequeueInputBuffer(500_000)
                if (i >= 0) codec.queueInputBuffer(i, 0, 0, lastPts + 1, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                drain(true)
                codec.stop()
            } finally {
                codec.release()
                try { if (started) muxer.stop() } finally { muxer.release() }
            }
        }

        private fun drain(eos: Boolean) {
            val until = System.nanoTime() + 3_000_000_000L
            while (true) {
                val o = codec.dequeueOutputBuffer(info, if (eos) 10_000 else 0)
                when {
                    o == MediaCodec.INFO_TRY_AGAIN_LATER -> if (!eos || System.nanoTime() > until) return
                    o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        track = muxer.addTrack(codec.outputFormat); muxer.start(); started = true
                    }
                    o >= 0 -> {
                        val b = codec.getOutputBuffer(o)!!
                        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) info.size = 0
                        if (info.size > 0 && started) {
                            b.position(info.offset); b.limit(info.offset + info.size)
                            muxer.writeSampleData(track, b, info)
                        }
                        codec.releaseOutputBuffer(o, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                    }
                }
            }
        }

        private fun fill(img: Image, f: Yuv) {
            val pl = img.planes
            val cw = w / 2; val ch = h / 2
            val yb = pl[0].buffer; val yr = pl[0].rowStride
            if (pl[0].pixelStride == 1) for (j in 0 until h) { yb.position(j * yr); yb.put(f.y, j * w, w) }
            else for (j in 0 until h) for (x in 0 until w) yb.put(j * yr + x * pl[0].pixelStride, f.y[j * w + x])
            val ub = pl[1].buffer; val vb = pl[2].buffer
            val ur = pl[1].rowStride; val vr = pl[2].rowStride
            val up = pl[1].pixelStride; val vp = pl[2].pixelStride
            if (up == 2 && vp == 2 && nv12(ub, vb)) {
                /* NV12: one interleaved U V U V plane, whole rows at once */
                for (j in 0 until ch) {
                    ub.position(j * ur)
                    val n = minOf(w, ub.limit() - j * ur)         /* the last V may sit past U's end */
                    ub.put(f.uv, j * w, n)
                    if (n < w) vb.put(j * vr + (cw - 1) * 2, f.uv[j * w + w - 1])
                }
            } else {
                val ru = ByteArray(cw); val rv = ByteArray(cw)
                for (j in 0 until ch) {
                    for (k in 0 until cw) { ru[k] = f.uv[j * w + 2 * k]; rv[k] = f.uv[j * w + 2 * k + 1] }
                    if (up == 1) { ub.position(j * ur); ub.put(ru) } else for (k in 0 until cw) ub.put(j * ur + k * up, ru[k])
                    if (vp == 1) { vb.position(j * vr); vb.put(rv) } else for (k in 0 until cw) vb.put(j * vr + k * vp, rv[k])
                }
            }
        }
        /* U then V in one buffer? (V's first byte is U's second) */
        private fun nv12(ub: java.nio.ByteBuffer, vb: java.nio.ByteBuffer): Boolean {
            if (ub.limit() < 2 || vb.limit() < 1) return false
            val keep = ub.get(1)
            ub.put(1, 0x5A); val a = vb.get(0)
            ub.put(1, 0x33); val b = vb.get(0)
            ub.put(1, keep)
            return a == 0x5A.toByte() && b == 0x33.toByte()
        }
    }

    /** 4:2:0, BT.709 limited range: Y plane + interleaved U V rows */
    class Yuv(val y: ByteArray, val uv: ByteArray)
    private fun toYuv(px: IntArray, w: Int, h: Int): Yuv {
        val y = ByteArray(w * h); val cw = w / 2
        val uv = ByteArray(w * (h / 2))
        for (i in 0 until w * h) {
            val p = px[i]
            val r = (p shr 16) and 255; val g = (p shr 8) and 255; val b = p and 255
            y[i] = (((47 * r + 157 * g + 16 * b + 128) shr 8) + 16).toByte()
        }
        for (j in 0 until h / 2) {
            val o = 2 * j * w; val o2 = o + w
            for (k in 0 until cw) {
                val x = 2 * k
                val a = px[o + x]; val b2 = px[o + x + 1]; val c = px[o2 + x]; val d = px[o2 + x + 1]
                val r = (((a shr 16) and 255) + ((b2 shr 16) and 255) + ((c shr 16) and 255) + ((d shr 16) and 255)) shr 2
                val g = (((a shr 8) and 255) + ((b2 shr 8) and 255) + ((c shr 8) and 255) + ((d shr 8) and 255)) shr 2
                val b = ((a and 255) + (b2 and 255) + (c and 255) + (d and 255)) shr 2
                uv[j * w + x] = (((-26 * r - 87 * g + 112 * b + 128) shr 8) + 128).coerceIn(0, 255).toByte()
                uv[j * w + x + 1] = (((112 * r - 102 * g - 10 * b + 128) shr 8) + 128).coerceIn(0, 255).toByte()
            }
        }
        return Yuv(y, uv)
    }

    companion object {
        private const val MAX_BUFFERS = 4
        private const val MAX_IN_FLIGHT = 6
        private const val MIME = "video/avc"

        /** largest 4:3 landscape size the H.264 encoder takes, up to 1920x1440 */
        fun videoSize(): Pair<Int, Int> {
            val caps = try {
                MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
                    .firstOrNull { it.isEncoder && it.supportedTypes.any { t -> t.equals(MIME, true) } }
                    ?.getCapabilitiesForType(MIME)?.videoCapabilities
            } catch (e: Exception) { null }
            for ((w, h) in listOf(1920 to 1440, 1600 to 1200, 1440 to 1080, 1280 to 960, 640 to 480))
                if (caps == null || caps.isSizeSupported(w, h)) return w to h
            return 640 to 480
        }
    }
}
