package com.ethercam.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import org.luaj.vm2.Globals
import org.luaj.vm2.LuaTable
import org.luaj.vm2.LuaValue
import org.luaj.vm2.Varargs
import org.luaj.vm2.lib.VarArgFunction
import org.luaj.vm2.lib.jse.JsePlatform
import java.io.File

/**
 * Runs config.lua and ui.lua from the app's files folder
 * (Android/data/com.ethercam.app/files/lua/), seeded from the APK's assets
 * on first run. Edited scripts are picked up within a second. A broken
 * script never takes the camera down: the last good one keeps running and
 * the error is shown on screen.
 */
class LuaHost(private val ctx: Context, private val cam: LuaTable,
              private val onConfig: (LuaValue) -> Unit) {
    val dir = File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "lua")
    private val files = listOf("config.lua", "ui.lua")
    private var globals: Globals? = null
    private var stamp = -1L
    var error: String? = null

    private var canvas: Canvas? = null
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val fonts = HashMap<String, Typeface>()
    private var font: Typeface = Typeface.MONOSPACE

    init {
        // Seed the scripts. .shipped/ keeps the copy the APK shipped last
        // time: when a new APK ships a different script, it replaces the
        // phone's copy only if that copy was never edited (still equals the
        // old shipped one). Edited scripts are never overwritten.
        dir.mkdirs()
        val shippedDir = File(dir, ".shipped").apply { mkdirs() }
        for (f in files) {
            val out = File(dir, f); val prev = File(shippedDir, f)
            val asset = ctx.assets.open("lua/$f").use { it.readBytes() }
            when {
                !out.exists() -> { out.writeBytes(asset); prev.writeBytes(asset) }
                !prev.exists() -> prev.writeBytes(asset)
                !asset.contentEquals(prev.readBytes()) -> {
                    if (out.readBytes().contentEquals(prev.readBytes())) out.writeBytes(asset)
                    prev.writeBytes(asset)
                }
            }
        }
        fonts["mono"] = Typeface.MONOSPACE; fonts["sans"] = Typeface.SANS_SERIF
        fonts["serif"] = Typeface.SERIF; fonts["bold"] = Typeface.DEFAULT_BOLD
        try { fonts["cmu"] = Typeface.createFromAsset(ctx.assets, "fonts/cmunvt.ttf") } catch (_: Exception) {}
        try { fonts["vcr"] = Typeface.createFromAsset(ctx.assets, "fonts/vcr_osd_mono.ttf") } catch (_: Exception) {}
        font = fonts["cmu"] ?: Typeface.MONOSPACE
    }

    /** put the shipped scripts back (cam.reset_scripts()) */
    fun resetScripts() {
        for (f in files) {
            val asset = ctx.assets.open("lua/$f").use { it.readBytes() }
            File(dir, f).writeBytes(asset); File(File(dir, ".shipped"), f).writeBytes(asset)
        }
        stamp = -1
    }

    fun reloadIfChanged() {
        val s = files.sumOf { File(dir, it).lastModified() }
        if (s != stamp) { stamp = s; load() }
    }

    fun load() {
        try {
            val g = JsePlatform.standardGlobals()
            g.set("ui", uiLib()); g.set("cam", cam)
            val cfg = g.load(File(dir, "config.lua").readText(), "@config.lua").call()
            g.load(File(dir, "ui.lua").readText(), "@ui.lua").call()
            onConfig(cfg)
            globals = g; error = null
        } catch (e: Throwable) {
            error = "script not reloaded:\n" + (e.message ?: e.toString())
        }
    }

    fun draw(c: Canvas, state: LuaTable) {
        canvas = c
        val saved = c.save()                 /* an error mid-push must not leave it turned */
        try {
            val f = globals?.get("draw")
            if (f != null && f.isfunction()) f.call(state)
        } catch (e: Throwable) { error = "ui.lua draw():\n" + (e.message ?: e.toString()) }
        finally { c.restoreToCount(saved); canvas = null }
    }

    fun touch(ev: LuaTable) {
        try {
            val f = globals?.get("touch")
            if (f != null && f.isfunction()) f.call(ev)
        } catch (e: Throwable) { error = "ui.lua touch():\n" + (e.message ?: e.toString()) }
    }

    // ---------- the ui.* drawing API ----------
    private fun col(v: LuaValue): Int = when {
        v.type() == LuaValue.TSTRING -> try { Color.parseColor(v.tojstring()) } catch (_: Exception) { Color.MAGENTA }
        v.isnumber() -> v.todouble().toLong().toInt()
        else -> Color.WHITE
    }
    private fun f(a: Varargs, i: Int) = a.arg(i).optdouble(0.0).toFloat()
    private fun fill(color: Int) = paint.apply { style = Paint.Style.FILL; this.color = color }
    private fun stroke(color: Int, w: Float) = paint.apply { style = Paint.Style.STROKE; this.color = color; strokeWidth = w }
    private fun fn(body: (Varargs) -> LuaValue?) = object : VarArgFunction() {
        override fun invoke(a: Varargs): Varargs = body(a) ?: LuaValue.NONE
    }

    private val osd = Paint(Paint.ANTI_ALIAS_FLAG)
    private var osdCapRatio = 0f
    /** text size so that a capital is 7 * d tall */
    private fun osdPaint(tf: Typeface, d: Float) {
        osd.typeface = tf
        if (osdCapRatio == 0f) {
            osd.textSize = 100f
            val r = android.graphics.Rect(); osd.getTextBounds("H", 0, 1, r)
            osdCapRatio = r.height() / 100f
        }
        osd.textSize = 7 * d / osdCapRatio
    }

    private fun uiLib(): LuaTable {
        val t = LuaTable()
        t.set("rect", fn { a -> canvas?.drawRect(f(a, 1), f(a, 2), f(a, 1) + f(a, 3), f(a, 2) + f(a, 4), fill(col(a.arg(5)))); null })
        t.set("rrect", fn { a ->
            canvas?.drawRoundRect(RectF(f(a, 1), f(a, 2), f(a, 1) + f(a, 3), f(a, 2) + f(a, 4)), f(a, 5), f(a, 5), fill(col(a.arg(6)))); null })
        t.set("circle", fn { a -> canvas?.drawCircle(f(a, 1), f(a, 2), f(a, 3), fill(col(a.arg(4)))); null })
        t.set("ring", fn { a -> canvas?.drawCircle(f(a, 1), f(a, 2), f(a, 3), stroke(col(a.arg(5)), f(a, 4))); null })
        t.set("line", fn { a ->
            stroke(col(a.arg(6)), f(a, 5)).strokeCap = Paint.Cap.ROUND
            canvas?.drawLine(f(a, 1), f(a, 2), f(a, 3), f(a, 4), paint); null })
        t.set("arc", fn { a ->   // arc(x, y, r, width, start_deg, sweep_deg, color)
            val r = f(a, 3)
            stroke(col(a.arg(7)), f(a, 4)).strokeCap = Paint.Cap.ROUND
            canvas?.drawArc(RectF(f(a, 1) - r, f(a, 2) - r, f(a, 1) + r, f(a, 2) + r), f(a, 5), f(a, 6), false, paint); null })
        t.set("text", fn { a ->  // text(str, x, y_top, size, color, align)
            paint.style = Paint.Style.FILL; paint.typeface = font
            paint.textSize = f(a, 4); paint.color = col(a.arg(5))
            paint.textAlign = when (a.arg(6).optjstring("left")) {
                "center" -> Paint.Align.CENTER; "right" -> Paint.Align.RIGHT; else -> Paint.Align.LEFT }
            canvas?.drawText(a.arg(1).tojstring(), f(a, 2), f(a, 3) - paint.fontMetrics.ascent, paint)
            paint.textAlign = Paint.Align.LEFT; null })
        t.set("text_width", fn { a ->
            paint.typeface = font; paint.textSize = f(a, 2)
            LuaValue.valueOf(paint.measureText(a.arg(1).tojstring()).toDouble()) })
        t.set("font", fn { a -> font = fonts[a.arg(1).optjstring("cmu")] ?: font; null })
        // osd(str, x, y_top, size, fill, align[, edge]) — camcorder OSD text:
        // VCR OSD Mono, white with a black edge; size = cap height / 7
        // (falls back to the built-in 5x7 dot matrix if the font is missing)
        t.set("osd", fn { a ->
            canvas?.let { c ->
                val alignS = a.arg(6).optjstring("left")
                val fill = if (a.arg(5).isnil()) Color.WHITE else col(a.arg(5))
                val edge = if (a.arg(7).isnil()) 0xE0000000.toInt() else col(a.arg(7))
                val vcr = fonts["vcr"]
                if (vcr == null) {
                    OsdFont.draw(c, a.arg(1).tojstring(), f(a, 2), f(a, 3), f(a, 4), fill, edge,
                        when (alignS) { "center" -> 0; "right" -> 1; else -> -1 })
                } else {
                    val str = a.arg(1).tojstring(); val d = f(a, 4)
                    osdPaint(vcr, d)
                    osd.textAlign = when (alignS) { "center" -> Paint.Align.CENTER; "right" -> Paint.Align.RIGHT; else -> Paint.Align.LEFT }
                    val base = f(a, 3) + 7 * d                       /* cap top at y */
                    osd.style = Paint.Style.STROKE; osd.strokeWidth = d * 0.9f; osd.color = edge
                    osd.strokeJoin = Paint.Join.MITER
                    c.drawText(str, f(a, 2), base, osd)
                    osd.style = Paint.Style.FILL; osd.color = fill
                    c.drawText(str, f(a, 2), base, osd)
                }
            }; null })
        t.set("osd_width", fn { a ->
            val vcr = fonts["vcr"]; val str = a.arg(1).tojstring(); val d = f(a, 2)
            LuaValue.valueOf((if (vcr == null) OsdFont.width(str, d) else { osdPaint(vcr, d); osd.measureText(str) }).toDouble()) })
        // push(x, y, degrees): move the origin to (x, y) and turn; pop() undoes it
        t.set("push", fn { a -> canvas?.let { it.save(); it.translate(f(a, 1), f(a, 2)); it.rotate(f(a, 3)) }; null })
        t.set("pop", fn { canvas?.restore(); null })
        t.set("rgba", fn { a ->
            val c = (a.arg(4).optint(255) shl 24) or (a.arg(1).optint(0) shl 16) or (a.arg(2).optint(0) shl 8) or a.arg(3).optint(0)
            LuaValue.valueOf((c.toLong() and 0xFFFFFFFFL).toDouble()) })
        return t
    }
}
