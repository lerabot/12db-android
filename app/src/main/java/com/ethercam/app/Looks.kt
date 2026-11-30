package com.ethercam.app

import org.luaj.vm2.LuaValue
import java.util.Random

/**
 * A look, as config.lua defines it. Per pixel, in this order (the firmware's
 * order: ISP saturation/contrast first, then the app's LUT):
 *   1. saturation around Rec.601 luma, contrast around mid-grey, brightness
 *   2. 256-entry LUT: per channel, or (luma = true) indexed by luma -> RGB
 * Grain is added after the 2x upscale, at the output size (stills only).
 * The preview shader (PreviewRenderer) does exactly steps 1-2.
 */
class Look(
    val name: String,
    val lutR: IntArray, val lutG: IntArray, val lutB: IntArray,
    val luma: Boolean,
    val sat: Float, val con: Float, val bri: Float,
    val grain: Int, val video: Boolean,
) {
    /** 256x1 RGBA texture bytes for the shader */
    fun lutBytes(): ByteArray {
        val b = ByteArray(256 * 4)
        for (i in 0 until 256) {
            b[i * 4] = lutR[i].toByte(); b[i * 4 + 1] = lutG[i].toByte()
            b[i * 4 + 2] = lutB[i].toByte(); b[i * 4 + 3] = 255.toByte()
        }
        return b
    }

    companion object {
        fun fromLua(t: LuaValue): Look {
            val name = t.get("name").optjstring("?")
            val f = t.get("lut")
            val r = IntArray(256) { it }; val g = IntArray(256) { it }; val b = IntArray(256) { it }
            if (f.isfunction()) for (i in 0 until 256) {
                val v = f.invoke(LuaValue.valueOf(i))
                r[i] = v.arg(1).toint().coerceIn(0, 255)
                g[i] = v.arg(2).toint().coerceIn(0, 255)
                b[i] = v.arg(3).toint().coerceIn(0, 255)
            }
            fun num(k: String, d: Double) = t.get(k).let { if (it.isnumber()) it.todouble() else d }
            return Look(
                name, r, g, b,
                t.get("luma").optboolean(false),
                num("sat", 1.0).toFloat(), num("con", 1.0).toFloat(), num("bri", 0.0).toFloat(),
                num("grain", 0.0).toInt().coerceIn(0, 60),
                t.get("noise").optjstring("film") == "video",
            )
        }
    }
}

/** camcorder "detail": unsharp mask on luma only. amount 0 = off; coring and
 * limit in 0-255 units (coring leaves fine texture/noise alone, limit caps
 * the halo). Menu DETAIL LEVEL 0 = the prototype's option C. */
class Detail(val amount: Float, val coring: Float, val limit: Float, val sigma: Float = 1.0f) {
    companion object {
        fun fromMenu(level: Int, coring: Int) = Detail(
            amount = (1.1f + 0.275f * level).coerceAtLeast(0f),
            coring = coring * 0.5f,
            limit = (28f + 4f * level).coerceAtLeast(0f))
    }
}

object LookMath {
    /** detail on packed ARGB pixels (w x h), in place */
    fun detail(px: IntArray, w: Int, h: Int, d: Detail) {
        if (d.amount <= 0f) return
        val n = w * h
        val y = FloatArray(n)
        for (i in 0 until n) {
            val p = px[i]
            y[i] = 0.299f * ((p shr 16) and 255) + 0.587f * ((p shr 8) and 255) + 0.114f * (p and 255)
        }
        val r = Math.ceil(3.0 * d.sigma).toInt()
        val k = FloatArray(2 * r + 1) { val x = (it - r).toFloat(); Math.exp((-x * x / (2 * d.sigma * d.sigma)).toDouble()).toFloat() }
        val ks = k.sum(); for (i in k.indices) k[i] /= ks
        val tmp = FloatArray(n)
        for (row in 0 until h) {                      /* horizontal pass */
            val o = row * w
            for (x in 0 until w) {
                var acc = 0f
                for (i in -r..r) acc += k[i + r] * y[o + (x + i).coerceIn(0, w - 1)]
                tmp[o + x] = acc
            }
        }
        for (row in 0 until h) {                      /* vertical pass + apply */
            for (x in 0 until w) {
                var b = 0f
                for (i in -r..r) b += k[i + r] * tmp[(row + i).coerceIn(0, h - 1) * w + x]
                val idx = row * w + x
                var dv = y[idx] - b
                dv = if (dv > 0) maxOf(dv - d.coring, 0f) else minOf(dv + d.coring, 0f)
                val add = Math.round((dv * d.amount).coerceIn(-d.limit, d.limit))
                if (add == 0) continue
                val p = px[idx]
                val rr = (((p shr 16) and 255) + add).coerceIn(0, 255)
                val gg = (((p shr 8) and 255) + add).coerceIn(0, 255)
                val bb = ((p and 255) + add).coerceIn(0, 255)
                px[idx] = (0xFF shl 24) or (rr shl 16) or (gg shl 8) or bb
            }
        }
    }

    /** steps 1-2 on packed ARGB pixels, in place; same maths as the shader */
    fun apply(px: IntArray, look: Look, baseSat: Float, baseCon: Float, trim: FloatArray = floatArrayOf(1f, 1f, 1f),
              baseBri: Float = 0f) {
        val sat = look.sat * baseSat; val con = look.con * baseCon; val bri = look.bri + baseBri
        val tr = trim[0] / 255f; val tg = trim[1] / 255f; val tb = trim[2] / 255f
        for (i in px.indices) {
            val p = px[i]
            var r = minOf(((p shr 16) and 255) * tr, 1f)          /* manual WB first */
            var g = minOf(((p shr 8) and 255) * tg, 1f)
            var b = minOf((p and 255) * tb, 1f)
            val y = 0.299f * r + 0.587f * g + 0.114f * b
            r = ((y + (r - y) * sat) - 0.5f) * con + 0.5f + bri
            g = ((y + (g - y) * sat) - 0.5f) * con + 0.5f + bri
            b = ((y + (b - y) * sat) - 0.5f) * con + 0.5f + bri
            r = r.coerceIn(0f, 1f); g = g.coerceIn(0f, 1f); b = b.coerceIn(0f, 1f)
            val out = if (look.luma) {
                val li = ((0.299f * r + 0.587f * g + 0.114f * b) * 255f + 0.5f).toInt().coerceIn(0, 255)
                (look.lutR[li] shl 16) or (look.lutG[li] shl 8) or look.lutB[li]
            } else {
                (look.lutR[(r * 255f + 0.5f).toInt()] shl 16) or
                    (look.lutG[(g * 255f + 0.5f).toInt()] shl 8) or
                    look.lutB[(b * 255f + 0.5f).toInt()]
            }
            px[i] = (0xFF shl 24) or out
        }
    }

    /** the firmware's upscale2x_rgb (9-3-3-1 bilinear), output row Y into dst */
    fun upscaleRow(src: IntArray, w: Int, h: Int, Y: Int, dst: IntArray, off: Int) {
        val y0 = Y / 2
        val y1 = if (Y and 1 == 1) minOf(y0 + 1, h - 1) else if (y0 > 0) y0 - 1 else 0
        val r0 = y0 * w; val r1 = y1 * w
        for (X in 0 until 2 * w) {
            val x0 = X / 2
            val x1 = if (X and 1 == 1) minOf(x0 + 1, w - 1) else if (x0 > 0) x0 - 1 else 0
            val a = src[r0 + x0]; val b = src[r0 + x1]; val c = src[r1 + x0]; val d = src[r1 + x1]
            val r = (9 * ((a shr 16) and 255) + 3 * ((b shr 16) and 255) +
                3 * ((c shr 16) and 255) + ((d shr 16) and 255) + 8) shr 4
            val g = (9 * ((a shr 8) and 255) + 3 * ((b shr 8) and 255) +
                3 * ((c shr 8) and 255) + ((d shr 8) and 255) + 8) shr 4
            val bl = (9 * (a and 255) + 3 * (b and 255) + 3 * (c and 255) + (d and 255) + 8) shr 4
            dst[off + X] = (0xFF shl 24) or (r shl 16) or (g shl 8) or bl
        }
    }
}

/**
 * The firmware's grain, exactly: a fixed-seed 1024x1024 table of uniform
 * integers in [-I, I], read at random offsets. Film grain adds the same value
 * to R, G and B; video noise (CineLike, DVX100-style) adds luma noise plus a
 * quarter-strength per-channel chroma speckle, weighted to the shadows.
 */
class Noise(private val intensity: Int, private val video: Boolean) {
    private val tab = table(intensity)
    private val rnd = Random()
    private val ox = IntArray(4) { rnd.nextInt(1024) }
    private val oy = IntArray(4) { rnd.nextInt(1024) }

    fun applyRow(px: IntArray, off: Int, w: Int, y: Int) {
        if (intensity == 0) return
        if (!video) {
            val row = ((y + oy[0]) and 1023) * 1024
            for (x in 0 until w) {
                val gv = tab[row + ((x + ox[0]) and 1023)].toInt()
                val p = px[off + x]
                val r = (((p shr 16) and 255) + gv).coerceIn(0, 255)
                val g = (((p shr 8) and 255) + gv).coerceIn(0, 255)
                val b = ((p and 255) + gv).coerceIn(0, 255)
                px[off + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
            return
        }
        val rl = ((y + oy[0]) and 1023) * 1024
        val rc0 = ((y + oy[1]) and 1023) * 1024
        val rc1 = ((y + oy[2]) and 1023) * 1024
        val rc2 = ((y + oy[3]) and 1023) * 1024
        for (x in 0 until w) {
            val p = px[off + x]
            val q0 = (p shr 16) and 255; val q1 = (p shr 8) and 255; val q2 = p and 255
            val wt = WT[(q0 * 299 + q1 * 587 + q2 * 114) / 1000]
            val nl = tab[rl + ((x + ox[0]) and 1023)].toInt()
            val n0 = nl + tab[rc0 + ((x + ox[1]) and 1023)] / 4
            val n1 = nl + tab[rc1 + ((x + ox[2]) and 1023)] / 4
            val n2 = nl + tab[rc2 + ((x + ox[3]) and 1023)] / 4
            val r = (q0 + n0 * wt / 256).coerceIn(0, 255)
            val g = (q1 + n1 * wt / 256).coerceIn(0, 255)
            val b = (q2 + n2 * wt / 256).coerceIn(0, 255)
            px[off + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
    }

    companion object {
        private val WT = IntArray(256) { val t = it / 255f; Math.round(256 * (1 - 0.65f * t * t)) }
        private val cache = HashMap<Int, ShortArray>()
        @Synchronized fun table(intensity: Int): ShortArray = cache.getOrPut(intensity) {
            val t = ShortArray(1024 * 1024)
            if (intensity > 0) {
                var st = -0x61c8864680b583ebL           /* 0x9E3779B97F4A7C15, the firmware seed */
                val m = (2 * intensity + 1).toLong()
                for (i in t.indices) {
                    st = st xor (st shl 13); st = st xor (st ushr 7); st = st xor (st shl 17)
                    t[i] = (java.lang.Long.remainderUnsigned(st, m) - intensity).toInt().toShort()
                }
            }
            t
        }
    }
}
