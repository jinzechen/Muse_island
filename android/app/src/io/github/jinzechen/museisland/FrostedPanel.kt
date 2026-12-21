package io.github.jinzechen.museisland

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.os.Handler
import android.os.Looper
import android.view.View
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 毛玻璃底：唤醒那张静态截图模糊一次，整个会话复用（苹果声音可视化.md
 * 的定案）。通话时旧版Muse Island 进程和 WebView 渲染各 118% CPU，实时窗口
 * 模糊是每帧的钱，买的是被盖住、基本不动的画面；静态图画面上几乎
 * 没区别，成本差一个数量级。
 *
 * 玻璃只给控件层：这张底只垫在 sheet 和控件坞下面，助手和对话直接落
 * 在压暗的模糊背景上，不进玻璃盒子（HIG materials.md › Liquid Glass：
 * 内容层不用玻璃）。压暗按截图平均亮度走，白底 App 垫得深、深色 App
 * 垫得浅，保证白字对比又透得出底下卡片的位置。
 */
object FrostedBackdrop {
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var sourceRef: Bitmap? = null
    @Volatile var blurred: Bitmap? = null; private set
    @Volatile var screenW = 0; private set
    @Volatile var screenH = 0; private set
    @Volatile private var generation = 0
    private val listeners = ArrayList<() -> Unit>()

    fun onReady(cb: () -> Unit) { synchronized(listeners) { if (!listeners.contains(cb)) listeners.add(cb) } }
    fun remove(cb: () -> Unit) { synchronized(listeners) { listeners.remove(cb) } }

    /**
     * 截图换了才重算（身份比对，tick 里反复调也便宜）。模糊在后台线程，
     * 算好再淡入，不挡长按出页；失败就留空，控件退成半透明中性灰照常用。
     */
    fun offer(shot: Bitmap?) {
        if (shot == null || shot === sourceRef || shot.isRecycled) return
        sourceRef = shot
        val gen = ++generation
        val sw = shot.width; val sh = shot.height
        Thread({
            try {
                val t0 = System.currentTimeMillis()
                val small = downscaleAndTreat(shot)
                val out = boxBlur(small, radius = 7, passes = 3)
                if (gen != generation) return@Thread   // 已经有更新的一张了
                blurred = out; screenW = sw; screenH = sh
                RunLog.i("布局", "静态毛玻璃算完 " + sw + "x" + sh + "→" + out.width + "x" +
                    out.height + " 耗时=" + (System.currentTimeMillis() - t0) + "ms，本会话不再重算")
                main.post { synchronized(listeners) { ArrayList(listeners) }.forEach { it() } }
            } catch (e: Exception) {
                RunLog.w("布局", "静态毛玻璃没算成，退中性底：" + e.message)
            }
        }, "museisland-frost").apply { isDaemon = true }.start()
    }

    fun clear() { generation++; sourceRef = null; blurred = null }

    /** 降采样到八分之一边长（反正要糊掉），顺手去饱和、按亮度压暗混灰。 */
    private fun downscaleAndTreat(shot: Bitmap): Bitmap {
        val w = max(24, shot.width / 8); val h = max(24, shot.height / 8)
        val small = Bitmap.createScaledBitmap(shot, w, h, true)
            .copy(Bitmap.Config.ARGB_8888, true)
        val px = IntArray(w * h)
        small.getPixels(px, 0, w, 0, 0, w, h)
        var lumSum = 0.0
        for (c in px) lumSum += 0.2126 * Color.red(c) + 0.7152 * Color.green(c) + 0.0722 * Color.blue(c)
        val lum = (lumSum / px.size / 255.0).toFloat()          // 0..1
        // 亮背景至少垫深（苹果那条 35% 只是地板，我们要读 20sp 白字）：
        // 纯白截图混完约 #3E3E42，白字对比 9:1 以上；深色截图少垫，色块还认得出
        val mix = 0.62f + 0.24f * lum                            // 混向中性深灰的比例
        val desat = 0.45f                                        // 去大半饱和，背景不跟挂断红打架
        val baseR = 30f; val baseG = 30f; val baseB = 35f
        for (i in px.indices) {
            val c = px[i]
            var r = Color.red(c).toFloat(); var g = Color.green(c).toFloat(); var b = Color.blue(c).toFloat()
            val gray = 0.2126f * r + 0.7152f * g + 0.0722f * b
            r += (gray - r) * desat; g += (gray - g) * desat; b += (gray - b) * desat
            r += (baseR - r) * mix; g += (baseG - g) * mix; b += (baseB - b) * mix
            px[i] = Color.rgb(r.roundToInt(), g.roundToInt(), b.roundToInt())
        }
        small.setPixels(px, 0, w, 0, 0, w, h)
        return small
    }

    /** 三遍盒式模糊 ≈ 高斯。小图上算，像素只有原图的六十四分之一。 */
    private fun boxBlur(src: Bitmap, radius: Int, passes: Int): Bitmap {
        val w = src.width; val h = src.height
        var px = IntArray(w * h); src.getPixels(px, 0, w, 0, 0, w, h)
        repeat(passes) {
            px = blurPass(px, w, h, radius, horizontal = true)
            px = blurPass(px, w, h, radius, horizontal = false)
        }
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(px, 0, w, 0, 0, w, h)
        return out
    }

    private fun blurPass(px: IntArray, w: Int, h: Int, r: Int, horizontal: Boolean): IntArray {
        val out = IntArray(px.size)
        val n = if (horizontal) w else h
        val lines = if (horizontal) h else w
        fun at(line: Int, i: Int): Int {
            val j = i.coerceIn(0, n - 1)
            return if (horizontal) px[line * w + j] else px[j * w + line]
        }
        for (line in 0 until lines) {
            var sr = 0; var sg = 0; var sb = 0
            for (i in -r..r) { val c = at(line, i); sr += Color.red(c); sg += Color.green(c); sb += Color.blue(c) }
            val cnt = 2 * r + 1
            for (i in 0 until n) {
                val idx = if (horizontal) line * w + i else i * w + line
                out[idx] = Color.rgb(sr / cnt, sg / cnt, sb / cnt)
                val drop = at(line, i - r); val add = at(line, i + r + 1)
                sr += Color.red(add) - Color.red(drop)
                sg += Color.green(add) - Color.green(drop)
                sb += Color.blue(add) - Color.blue(drop)
            }
        }
        return out
    }
}

/**
 * 一块玻璃：圆角裁切里画模糊图对应的那块区域（按自己在屏幕上的位置
 * 取样，sheet 和通话坞的玻璃同色温，像同一块材质切开的），加细白边和
 * 顶部一道高光。没图时是中性深底，形状一模一样，入场不等截图。
 */
class FrostedView(ctx: Context, private val radiusDp: Float = 36f) : View(ctx) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; color = IslandColors.BORDER
    }
    private val highlight = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private val rect = RectF()
    private val srcRect = Rect()
    private val loc = IntArray(2)
    private var fadeInAt = 0L
    private var shownBitmap: Bitmap? = null
    private val onBackdrop: () -> Unit = { invalidate() }

    /** 玻璃之上的额外压暗（通话坞比 sheet 深一档，控件层级说得清）。 */
    var extraDim = 0

    init { isClickable = false; isFocusable = false }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); FrostedBackdrop.onReady(onBackdrop) }
    override fun onDetachedFromWindow() { FrostedBackdrop.remove(onBackdrop); super.onDetachedFromWindow() }
    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b); if (changed) invalidate()
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        if (w <= 0 || h <= 0) return
        val radius = dp(radiusDp).toFloat()
        rect.set(0f, 0f, w, h)
        path.reset(); path.addRoundRect(rect, radius, radius, Path.Direction.CW)
        c.save(); c.clipPath(path)
        paint.shader = null; paint.alpha = 255
        paint.color = IslandColors.SHEET_FALLBACK
        c.drawRect(rect, paint)
        val bmp = FrostedBackdrop.blurred
        if (bmp != null && !bmp.isRecycled && FrostedBackdrop.screenW > 0) {
            if (bmp !== shownBitmap) { shownBitmap = bmp; fadeInAt = System.currentTimeMillis() }
            val fade = ((System.currentTimeMillis() - fadeInAt) / 220f).coerceIn(0f, 1f)
            if (fade < 1f) postInvalidateOnAnimation()
            getLocationOnScreen(loc)
            val kx = bmp.width.toFloat() / FrostedBackdrop.screenW
            val ky = bmp.height.toFloat() / FrostedBackdrop.screenH
            // 位置读不到（还没上屏）就按贴底取样，布局一变会重画纠正
            val sx = if (loc[0] == 0 && loc[1] == 0) 0 else loc[0]
            val sy = if (loc[0] == 0 && loc[1] == 0)
                max(0, FrostedBackdrop.screenH - height) else loc[1]
            srcRect.set(
                (sx * kx).toInt().coerceIn(0, bmp.width - 1),
                (sy * ky).toInt().coerceIn(0, bmp.height - 1),
                ((sx + width) * kx).toInt().coerceIn(1, bmp.width),
                ((sy + height) * ky).toInt().coerceIn(1, bmp.height))
            paint.alpha = (255 * fade).toInt()
            c.drawBitmap(bmp, srcRect, rect, paint)
            paint.alpha = 255
        }
        if (extraDim > 0) {
            paint.color = IslandColors.withAlpha(0xFF101014.toInt(), extraDim)
            c.drawRect(rect, paint)
        }
        // 顶部高光：玻璃受光的那一线，往下 28dp 散掉
        highlight.shader = LinearGradient(0f, 0f, 0f, dp(28).toFloat(),
            0x2EFFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, w, min(h, dp(28).toFloat()), highlight)
        c.restore()
        border.strokeWidth = max(1f, resources.displayMetrics.density * 0.7f)
        val inset = border.strokeWidth / 2f
        c.drawRoundRect(RectF(inset, inset, w - inset, h - inset), radius, radius, border)
    }
}
