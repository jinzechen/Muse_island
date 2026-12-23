package com.nailong.shell

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sin

/**
 * 奶龙实时动画渲染器（高清平滑版）：原图连续仿射变换，状态驱动。
 * 形象是奶龙本人原图，不重画。纯 Kotlin 原生。
 */
object NailongRenderer {
    private var bodyBmp: Bitmap? = null
    private val PAINT = Paint(
            Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG).apply {
        isFilterBitmap = true
    }
    private val SHADOW = Paint(Paint.ANTI_ALIAS_FLAG)

    @JvmStatic @Synchronized fun body(ctx: Context): Bitmap? {
        if (bodyBmp == null) {
            val o = BitmapFactory.Options().apply {
                inScaled = false
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            bodyBmp = try {
                ctx.assets.open("nailong_hd.png").use { BitmapFactory.decodeStream(it, null, o) }
            } catch (e: Exception) {
                Bitmap.createBitmap(819, 1287, Bitmap.Config.ARGB_8888)
            }
            bodyBmp?.setHasMipMap(true)
        }
        return bodyBmp
    }

    enum class Mode { GUARD, LISTEN, THINK, SPEAK, SCAN, PAUSED, WORK }

    @JvmStatic fun modeOf(s: String?): Mode {
        if (s == null) return Mode.GUARD
        if (s.contains("工作") || s.contains("敲键盘") || s.contains("编辑") || s.contains("创建") ||
                s.contains("验证") || s.contains("补丁") || s.contains("正在回复") ||
                s.contains("检查") || s.contains("构建") || s.contains("装机")) return Mode.WORK
        if (s.contains("听")) return Mode.LISTEN
        if (s.contains("思考") || s.contains("想")) return Mode.THINK
        if (s.contains("说话") || s.contains("外放")) return Mode.SPEAK
        if (s.contains("窗口") || s.contains("分析") || s.contains("扫")) return Mode.SCAN
        if (s.contains("暂停")) return Mode.PAUSED
        return Mode.GUARD
    }

    @JvmStatic fun islandFrame(ctx: Context, state: String?): Bitmap {
        val out = Bitmap.createBitmap(512, 512, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        c.drawColor(0xFF000000.toInt())
        drawIslandZoom(c, ctx, 512f, 512f, System.currentTimeMillis(), modeOf(state))
        return out
    }

    private var lastMode: Mode? = null
    private var modeStart = 0L
    fun phaseSec(t: Long, m: Mode): Double {
        if (m != lastMode) { lastMode = m; modeStart = t }
        return (t - modeStart) / 1000.0
    }

    private class Motion(val sway: Double, val bob: Double, val breathe: Double, val lean: Double)

    private fun islandMotion(sec: Double, m: Mode): Motion = when (m) {
        Mode.WORK -> Motion(sin(sec * 9.0) * 1.4, abs(sin(sec * 9.0)) * -0.055, sin(sec * 9.0) * 0.014, 0.07)
        Mode.SPEAK -> Motion(sin(sec * 3.4) * 2.8, sin(sec * 6.8) * -0.022, sin(sec * 3.4) * 0.022, 0.02)
        Mode.LISTEN -> Motion(sin(sec * 1.6) * 1.2, sin(sec * 3.2) * -0.008, sin(sec * 2.0) * 0.016, 0.09)
        Mode.THINK -> Motion(sin(sec * 1.2) * 4.2, sin(sec * 2.4) * -0.012, sin(sec * 1.6) * 0.014, -0.03)
        Mode.SCAN -> Motion(sin(sec * 2.6) * 5.0, 0.0, sin(sec * 2.6) * 0.012, 0.0)
        Mode.PAUSED -> Motion(0.0, 0.0, sin(sec * 1.0) * 0.006, 0.0)
        Mode.GUARD -> Motion(sin(sec * 1.8) * 2.0, sin(sec * 3.6) * -0.010, sin(sec * 2.2) * 0.020, 0.01)
    }

    @JvmStatic fun drawIslandZoom(c: Canvas, ctx: Context, w: Float, h: Float, t: Long, m: Mode) {
        val b = body(ctx) ?: return
        val mo = islandMotion(phaseSec(t, m), m)
        val scale = (w / b.width) * 1.38f
        val dw = b.width * scale
        val dh = b.height * scale
        val cx = w / 2f
        val top = -dh * 0.015f + (mo.bob * h).toFloat()
        c.save(); c.translate(cx, top + dh); c.rotate(mo.sway.toFloat()); c.skew((-mo.lean).toFloat(), 0f)
        c.scale((1 + mo.breathe * 0.7).toFloat(), (1 + mo.breathe).toFloat())
        c.drawBitmap(b, null, RectF(-dw / 2f, -dh, dw / 2f, 0f), PAINT); c.restore()
    }

    @JvmStatic fun expandFrame(ctx: Context, state: String?): Bitmap {
        val out = Bitmap.createBitmap(360, 560, Bitmap.Config.ARGB_8888)
        drawFullBody(Canvas(out), ctx, 360f, 560f, System.currentTimeMillis(), modeOf(state), 1.6)
        return out
    }

    private fun fullMotion(sec: Double, m: Mode): Motion = when (m) {
        Mode.WORK -> Motion(sin(sec * 7.0) * 1.1, abs(sin(sec * 7.0)) * -0.038, sin(sec * 7.0) * 0.012, 0.055)
        Mode.SPEAK -> Motion(sin(sec * 3.4) * 2.6, sin(sec * 6.8) * -0.018, sin(sec * 3.4) * 0.02, 0.02)
        Mode.LISTEN -> Motion(sin(sec * 1.8) * 2.2, sin(sec * 3.6) * -0.012, sin(sec * 2.2) * 0.018, 0.05)
        Mode.THINK -> Motion(sin(sec * 1.4) * 3.6, sin(sec * 2.8) * -0.010, sin(sec * 1.8) * 0.015, -0.02)
        Mode.SCAN -> Motion(sin(sec * 2.6) * 4.5, sin(sec * 5.2) * -0.012, sin(sec * 2.6) * 0.015, 0.0)
        Mode.PAUSED -> Motion(sin(sec * 0.8) * 0.8, 0.0, sin(sec * 1.2) * 0.008, 0.0)
        Mode.GUARD -> Motion(sin(sec * 2.0) * 2.8, sin(sec * 4.0) * -0.016, sin(sec * 2.4) * 0.022, 0.01)
    }

    @JvmStatic fun drawFullBody(c: Canvas, ctx: Context, w: Float, h: Float, t: Long, m: Mode) {
        drawFullBody(c, ctx, w, h, t, m, 1.0)
    }

    @JvmStatic fun drawFullBody(c: Canvas, ctx: Context, w: Float, h: Float, t: Long, m: Mode, amp: Double) {
        val b = body(ctx) ?: return
        val mo = fullMotion(phaseSec(t, m) + 10.0, m)
        val sway = mo.sway * amp
        val bob = mo.bob * amp
        val breathe = mo.breathe * amp
        val lean = mo.lean * min(amp, 1.6)
        val scale = min(w / b.width, h / b.height) * 0.99f
        val dw = b.width * scale
        val dh = b.height * scale
        val cx = w / 2f
        val feetY = h * 0.995f + (bob * h).toFloat()
        SHADOW.color = 0x55000000
        c.drawOval(RectF(cx - dw * 0.34f, feetY - h * 0.035f,
                cx + dw * 0.34f, feetY + h * 0.012f), SHADOW)
        c.save()
        c.translate(cx, feetY)
        c.rotate(sway.toFloat())
        c.skew((-lean).toFloat(), 0f)
        c.scale((1 + breathe * 0.7).toFloat(), (1 + breathe).toFloat())
        c.drawBitmap(b, null, RectF(-dw / 2f, -dh, dw / 2f, 0f), PAINT)
        c.restore()
    }

    @JvmStatic fun draw(c: Canvas, ctx: Context, w: Float, h: Float, t: Long, m: Mode,
                          zoom: Float, centerY: Float) {
        drawFullBody(c, ctx, w, h, t, m)
    }
}
