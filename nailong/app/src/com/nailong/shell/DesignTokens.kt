package com.nailong.shell

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Handler
import android.os.Looper
import android.view.Choreographer
import android.view.View
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * 三色令牌 + 共用帧时钟（2026-12-21 十四问，B 套）。
 *
 * 三色只有三色：中性灰阶管结构，奶龙黄到暖白管奶龙在场和声音，
 * 红只给挂断一颗钮。旧版 Phase→绿蓝青橙那张颜色表整张拆掉，
 * 状态只靠文字和明暗说清（苹果仓库 color.md › Inclusive color）。
 * 当前 App、冻结帧、网页是内容不是我们的控件，保原色，不在这张表里。
 */
object NailongColors {
    val SHEET_FALLBACK = 0xFF232329.toInt()   // 毛玻璃没截图时的中性底
    val GLASS_FILL = 0xB82C2C30.toInt()       // 控件层玻璃（半透明，底下模糊透得出）
    val GLASS_FILL_SOLID = 0xFF2C2C30.toInt()
    val GRAY_BTN = 0xFF48484C.toInt()         // 玻璃上的次级钮
    val GRAY_BTN_DIM = 0xFF3A3A3E.toInt()
    val USER_BUBBLE = 0xFF4A4A50.toInt()      // 用户气泡：灰，不是旧版的蓝
    val BORDER = 0x42FFFFFF
    val BORDER_SOFT = 0x26FFFFFF
    val TEXT = 0xFFFFFFFF.toInt()
    val TEXT_SEC = 0xB3EBEBF5.toInt()         // secondaryLabel 一档，不再往淡了用
    val TEXT_TER = 0x99EBEBF5.toInt() // s119 hint对比:45%→60% alpha,小字过4.5:1
    val YELLOW = 0xFFFFD60A.toInt()           // 奶龙黄
    val WARM_WHITE = 0xFFFFF8E0.toInt()
    val RED = 0xFFFF453A.toInt()              // 只挂断，别处不许出现
    val BASELINE_GRAY = 0xFF8E8E93.toInt()    // 没样本的灰

    fun withAlpha(color: Int, alpha: Int): Int =
        (alpha.coerceIn(0, 255) shl 24) or (color and 0x00FFFFFF)

    /** 黄到暖白，t=0 黄、1 暖白。电平和光共用同一条同色系。 */
    fun yellowToWarm(t: Float): Int {
        val k = t.coerceIn(0f, 1f)
        fun ch(a: Int, b: Int) = (a + (b - a) * k).toInt()
        return (0xFF shl 24) or (ch(255, 255) shl 16) or (ch(214, 248) shl 8) or ch(10, 224)
    }
}

/** s119苹果设计令牌(逆向references/hig原文):字阶typography Large默认,
 *  间距4pt网格layout,触控44 buttons/accessibility,圆角同心,动效220ms克制motion。
 *  新UI只准从这里取数,不再散写魔法字号。岛几何冻结不在此列。 */
object AppleTokens {
    const val TITLE3 = 20f; const val HEADLINE = 17f; const val BODY = 17f
    const val CALLOUT = 16f; const val SUBHEAD = 15f; const val FOOTNOTE = 13f
    const val CAPTION1 = 12f; const val CAPTION2 = 11f
    const val SPACE4 = 4; const val SPACE8 = 8; const val SPACE12 = 12
    const val SPACE16 = 16; const val SPACE20 = 20; const val SPACE24 = 24
    const val RADIUS_S = 10; const val RADIUS_M = 14; const val RADIUS_L = 18
    const val HIT = 44; const val MOTION_MS = 220L
}

fun Context.dp(v: Float): Int = (v * resources.displayMetrics.density + 0.5f).toInt()
fun Context.dp(v: Int): Int = dp(v.toFloat())
fun View.dp(v: Float): Int = context.dp(v)
fun View.dp(v: Int): Int = context.dp(v)

fun roundedBg(fill: Int, radiusPx: Float, stroke: Int = 0, strokePx: Int = 1): GradientDrawable =
    GradientDrawable().apply {
        setColor(fill); cornerRadius = radiusPx
        if (stroke != 0) setStroke(strokePx, stroke)
    }

fun rippleOf(base: Drawable): RippleDrawable =
    RippleDrawable(ColorStateList.valueOf(0x2EFFFFFF), base, null)

/**
 * 共用帧时钟：边缘光和能量条同一个 Choreographer 回调，按 VSync 出帧，
 * 60fps 上限，包络一帧只推进一次（卡顿报告第三段的度：动画按 60fps
 * 出帧 16.7ms 且要稳，不用 postInvalidateDelayed(33) 把通话拖成 30fps，
 * 也不提高 30Hz 电平桥的频率，插值抹平靠包络）。
 *
 * 没人看得见、或没样本又没电平时自己降到低频检查，不白烧 CPU——
 * 旧版通话时奶龙进程 118% CPU，这个账不能再记。
 */
object FrameClock {
    interface Ticker {
        /** 返回 true 表示还想下一帧（有电平/动画没停）。 */
        fun onFrame(nowMs: Long, dtMs: Long): Boolean
        fun frameView(): View
    }

    private val tickers = ArrayList<Ticker>()
    private val handler = Handler(Looper.getMainLooper())
    private var running = false
    private var lastFrameMs = 0L
    private val intervals = ArrayList<Long>(600)

    private val callback = Choreographer.FrameCallback { frameTimeNanos ->
        if (!running) return@FrameCallback
        val now = frameTimeNanos / 1_000_000L
        // 120Hz 屏上每隔一拍出一帧，封在 60fps；60Hz 屏拍拍都出
        if (lastFrameMs != 0L && now - lastFrameMs < 13L) {
            Choreographer.getInstance().postFrameCallback(thisRef()); return@FrameCallback
        }
        val dt = if (lastFrameMs == 0L) 16L else (now - lastFrameMs).coerceIn(1L, 250L)
        if (lastFrameMs != 0L && intervals.size < 3600) intervals.add(now - lastFrameMs)
        lastFrameMs = now
        AudioLevels.tickEnvelope()   // 包络一帧推进一次，光和条读同一份数
        var anyVisible = false
        var anyActive = false
        for (t in ArrayList(tickers)) {
            if (!t.frameView().isShown) continue
            anyVisible = true
            if (t.onFrame(now, dt)) anyActive = true
        }
        if (tickers.isEmpty()) { running = false; return@FrameCallback }
        if (!anyVisible || !anyActive) {
            // 藏起来了或彻底静了：退到 250ms 一看，有声音/露脸再回 VSync
            handler.postDelayed({
                if (running) Choreographer.getInstance().postFrameCallback(thisRef())
            }, if (anyVisible) 120L else 300L)
        } else {
            Choreographer.getInstance().postFrameCallback(thisRef())
        }
    }

    private fun thisRef(): Choreographer.FrameCallback = callback

    fun register(t: Ticker) {
        if (!tickers.contains(t)) tickers.add(t)
        if (!running) {
            running = true; lastFrameMs = 0L; intervals.clear()
            Choreographer.getInstance().postFrameCallback(callback)
        }
    }

    fun unregister(t: Ticker) {
        tickers.remove(t)
        if (tickers.isEmpty() && running) {
            running = false
            Choreographer.getInstance().removeFrameCallback(callback)
            logFrameStats()
        }
    }

    /** 关页打一行中位数/99 分位/最长帧，和卡顿那套报告对口径。 */
    fun logFrameStats() {
        if (intervals.size < 30) return
        val s = intervals.sorted()
        fun pct(p: Double) = s[((s.size - 1) * p).toInt()]
        RunLog.i("帧", "长按页帧间隔 n=" + s.size + " 中位=" + pct(0.5) + "ms 99分位=" +
            pct(0.99) + "ms 最长=" + s.last() + "ms（60fps 上限，静止时降频不计入动画质量）")
        intervals.clear()
    }
}

/**
 * 纯图标一套（2026-12-21 收官段，用户亲眼认过预览 1 那套，全认得出）。
 *
 * 形按预览画：笔圈一块、屏幕加眼睛、框住的字行、录音点加暂停、
 * 时间线、地球、向下箭头，通话坞双竖线/麦克风斜杠/红圆倒扣话筒。
 * 全是自己画的矢量（01 简报建议的 Material Symbols 语义，路径没取
 * 任何库的，闭源三家的素材更没碰），一种线宽、圆头圆角，跟苹果
 * 那套柔和感走。黄色只点在关键那一笔上（笔迹、瞳孔、第一颗时间
 * 点），控件本体还是黑白灰——三色令牌没破，炫酷只给光。
 *
 * 视觉上没字不等于没标签：每个用图标的控件都必须给
 * contentDescription，调用方那边的规矩，苹果仓库 accessibility 一条。
 */
private val unknownIcons = HashSet<String>()

class LineIcon(
    private val kind: String,
    private var color: Int,
    private val sizePx: Int,
    private val strokePx: Float,
    private val accent: Int = NailongColors.YELLOW
) : Drawable() {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)

    fun setTintColor(c: Int) { color = c; invalidateSelf() }
    override fun getIntrinsicWidth() = sizePx
    override fun getIntrinsicHeight() = sizePx
    override fun setAlpha(alpha: Int) { p.alpha = alpha; fill.alpha = alpha }
    override fun setColorFilter(cf: ColorFilter?) { p.colorFilter = cf }
    @Deprecated("deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT

    override fun draw(c: Canvas) {
        val b = bounds
        // 按钮前景层给的是整颗按钮的边界，图标尺寸还是自己那份，
        // 只借边界的中心。边界比图标小时跟着缩，不许画出界
        val s = minOf(minOf(b.width(), b.height()).toFloat(), sizePx.toFloat())
        if (s <= 0) return
        val cx = b.exactCenterX(); val cy = b.exactCenterY(); val u = s / 24f
        p.color = color; p.strokeWidth = strokePx; fill.color = color
        fun line(x1: Float, y1: Float, x2: Float, y2: Float, paint: Paint = p) =
            c.drawLine(cx + x1 * u, cy + y1 * u, cx + x2 * u, cy + y2 * u, paint)
        fun dot(x: Float, y: Float, r: Float, col: Int = color) {
            fill.color = col; c.drawCircle(cx + x * u, cy + y * u, r * u, fill); fill.color = color
        }
        fun accentPaint(): Paint = Paint(p).apply { color = accent }
        fun roundRect(l: Float, t: Float, r: Float, bt: Float, rad: Float, paint: Paint = p) =
            c.drawRoundRect(RectF(cx + l * u, cy + t * u, cx + r * u, cy + bt * u), rad * u, rad * u, paint)
        // 话筒单独一处:倒扣和斜着共用同一只。图形按包围盒在 24 格里
        // 居中过——旧版弧和端头全画在中心线以下(包围盒中心约 +2.8),
        // 按钮居中修好后它还会低一截,所以坐标本身居中,不是手调按钮偏移。
        // 方向也翻正了:倒扣是拱形朝上、两头朝下,旧版画成微笑弧
        fun handset() {
            val w = Paint(p).apply { strokeWidth = strokePx * 2.1f }
            val arc = Path()
            arc.addArc(RectF(cx - 8f * u, cy - 2.2f * u, cx + 8f * u, cy + 13.8f * u), 218f, 104f)
            c.drawPath(arc, w)
            c.save(); c.rotate(32f, cx - 7.2f * u, cy + 0.6f * u)
            roundRect(-9.6f, -1.8f, -4.8f, 2.8f, 2.3f, fill); c.restore()
            c.save(); c.rotate(-32f, cx + 7.2f * u, cy + 0.6f * u)
            roundRect(4.8f, -1.8f, 9.6f, 2.8f, 2.3f, fill); c.restore()
        }
        when (kind) {
            "pause" -> { val w = Paint(p).apply { strokeWidth = strokePx * 1.5f }
                line(-3.2f, -6f, -3.2f, 6f, w); line(3.2f, -6f, 3.2f, 6f, w) }
            "play" -> {
                val path = Path()
                path.moveTo(cx - 4f * u, cy - 6.5f * u); path.lineTo(cx + 6.5f * u, cy)
                path.lineTo(cx - 4f * u, cy + 6.5f * u); path.close(); c.drawPath(path, fill)
            }
            "mic", "mic-off" -> {
                roundRect(-3.4f, -8.5f, 3.4f, 1.5f, 3.4f)
                val arc = Path()
                arc.addArc(RectF(cx - 6.8f * u, cy - 4f * u, cx + 6.8f * u, cy + 6.5f * u), 18f, 144f)
                c.drawPath(arc, p)
                line(0f, 6.8f, 0f, 9.5f)
                if (kind == "mic-off") line(-8.5f, 8.5f, 8.5f, -8.5f)
            }
            "phone-down" -> handset()
            "phone" -> { c.save(); c.rotate(-45f, cx, cy); handset(); c.restore() }
            "lasso" -> {
                // 笔圈一块：黄笔迹没闭合，白笔停在右上
                val path = Path()
                for (i in 0..44) {
                    val a = -0.7f + i / 44f * 2f * PI.toFloat() * 0.86f
                    val r = 7.6f + 1.0f * sin(a * 3f + 1f)
                    val x = cx + (r * cos(a) - 1f) * u; val y = cy + (r * 0.92f * sin(a) + 1f) * u
                    if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                c.drawPath(path, Paint(accentPaint()).apply { strokeWidth = strokePx * 1.15f })
                val w = Paint(p).apply { strokeWidth = strokePx * 1.5f }
                line(4.2f, -3.4f, 8.6f, -7.8f, w)          // 笔杆
                val tip = Path()
                tip.moveTo(cx + 2.2f * u, cy - 1.6f * u)
                tip.lineTo(cx + 4.6f * u, cy - 5.2f * u)
                tip.lineTo(cx + 6f * u, cy - 3.8f * u); tip.close()
                c.drawPath(tip, fill)
            }
            "eye", "eye-screen" -> {
                roundRect(-9.5f, -7f, 9.5f, 7f, 3f)
                val path = Path()
                path.moveTo(cx - 6.5f * u, cy)
                path.quadTo(cx, cy - 6.5f * u, cx + 6.5f * u, cy)
                path.quadTo(cx, cy + 6.5f * u, cx - 6.5f * u, cy)
                c.drawPath(path, p); dot(0f, 0f, 2.2f, accent)
            }
            "screen-text", "text" -> {
                // 框住的字行：取景四角加三行字，中间一行黄
                for ((sx, sy) in listOf(-1f to -1f, 1f to -1f, -1f to 1f, 1f to 1f)) {
                    line(sx * 9.5f, sy * 5f, sx * 9.5f, sy * 9f)
                    line(sx * 9.5f, sy * 9f, sx * 5f, sy * 9f)
                }
                line(-4.5f, -4f, 4.5f, -4f)
                line(-4.5f, 0f, 4.5f, 0f, accentPaint())
                line(-4.5f, 4f, 1.5f, 4f)
            }
            "record-pause" -> {
                c.drawCircle(cx, cy, 8f * u, p)
                val w = Paint(p).apply { strokeWidth = strokePx * 1.3f }
                line(-2.4f, -3.8f, -2.4f, 3.8f, w); line(2.4f, -3.8f, 2.4f, 3.8f, w)
                dot(7.6f, -7.6f, 2f, accent)
            }
            "screen-record" -> {
                // s173 录屏:屏框+实心圆点,跟系统录屏同一语汇
                roundRect(-9.5f, -7f, 9.5f, 7f, 3f)
                dot(0f, 0f, 3.4f, NailongColors.RED)
            }
            "screen-stop" -> {
                roundRect(-9.5f, -7f, 9.5f, 7f, 3f)
                val r = Paint(fill).apply { color = NailongColors.RED }
                c.drawRoundRect(RectF(cx - 3.4f * u, cy - 3.4f * u, cx + 3.4f * u, cy + 3.4f * u),
                    1.2f * u, 1.2f * u, r)
            }
            "record" -> { c.drawCircle(cx, cy, 8.2f * u, p); dot(0f, 0f, 3.6f, accent) }
            "record-off" -> { c.drawCircle(cx, cy, 8.2f * u, p); line(-6f, 6f, 6f, -6f) }
            "log" -> {
                // 时间线：三颗点三行，第一颗黄
                val ys = floatArrayOf(-6.5f, 0f, 6.5f)
                line(-7f, -6.5f, -7f, 6.5f, Paint(p).apply { strokeWidth = strokePx * 0.7f })
                for ((i, y) in ys.withIndex()) {
                    dot(-7f, y, 1.9f, if (i == 0) accent else color)
                    line(-2.5f, y, if (i == 2) 4f else 8.5f, y)
                }
            }
            "globe" -> {
                c.drawCircle(cx, cy, 9f * u, p)
                c.drawOval(RectF(cx - 4.2f * u, cy - 9f * u, cx + 4.2f * u, cy + 9f * u), p)
                line(-9f, 0f, 9f, 0f)
                val t = Path(); t.addArc(RectF(cx - 9f * u, cy - 12f * u, cx + 9f * u, cy + 2f * u), 25f, 130f)
                val bt = Path(); bt.addArc(RectF(cx - 9f * u, cy - 2f * u, cx + 9f * u, cy + 12f * u), 205f, 130f)
                c.drawPath(t, p); c.drawPath(bt, p)
            }
            "chevron-down" -> { line(-6f, -2.5f, 0f, 3.5f); line(6f, -2.5f, 0f, 3.5f) }
            "chevron-left" -> { line(2.5f, -6.5f, -3.5f, 0f); line(2.5f, 6.5f, -3.5f, 0f) }
            "plus" -> { line(-6f, 0f, 6f, 0f); line(0f, -6f, 0f, 6f) }
            "send" -> { val w = Paint(p).apply { strokeWidth = strokePx * 1.3f }
                line(0f, 7f, 0f, -7f, w); line(-5f, -2.5f, 0f, -7.5f, w); line(5f, -2.5f, 0f, -7.5f, w) }
            "more" -> for (dx in intArrayOf(-6, 0, 6)) dot(dx.toFloat(), 0f, 1.7f)
            "retry" -> {
                val arc = Path()
                arc.addArc(RectF(cx - 7.5f * u, cy - 7.5f * u, cx + 7.5f * u, cy + 7.5f * u), -40f, 300f)
                c.drawPath(arc, p)
                line(7.8f, -8.5f, 5.6f, -4.6f); line(7.8f, -8.5f, 3.6f, -7.6f)
            }
            "warning" -> {
                val path = Path()
                path.moveTo(cx, cy - 8.5f * u); path.lineTo(cx + 9f * u, cy + 7f * u)
                path.lineTo(cx - 9f * u, cy + 7f * u); path.close(); c.drawPath(path, p)
                line(0f, -3f, 0f, 2.5f, accentPaint()); dot(0f, 5.2f, 1.2f, accent)
            }
            "share" -> {
                line(0f, 3f, 0f, -8f); line(-4f, -4.5f, 0f, -8.5f); line(4f, -4.5f, 0f, -8.5f)
                val path = Path()
                path.moveTo(cx - 7.5f * u, cy - 2f * u); path.lineTo(cx - 7.5f * u, cy + 7f * u)
                path.quadTo(cx - 7.5f * u, cy + 9f * u, cx - 5.5f * u, cy + 9f * u)
                path.lineTo(cx + 5.5f * u, cy + 9f * u)
                path.quadTo(cx + 7.5f * u, cy + 9f * u, cx + 7.5f * u, cy + 7f * u)
                path.lineTo(cx + 7.5f * u, cy - 2f * u); c.drawPath(path, p)
            }
            "copy" -> {
                roundRect(-2f, -9f, 9f, 2f, 2.5f)
                roundRect(-9f, -2f, 2f, 9f, 2.5f)
            }
            "trash" -> {
                line(-8f, -6f, 8f, -6f); line(-3f, -6f, -3f, -9f); line(3f, -6f, 3f, -9f); line(-3f, -9f, 3f, -9f)
                val path = Path()
                path.moveTo(cx - 6.5f * u, cy - 6f * u); path.lineTo(cx - 5.5f * u, cy + 8f * u)
                path.lineTo(cx + 5.5f * u, cy + 8f * u); path.lineTo(cx + 6.5f * u, cy - 6f * u)
                c.drawPath(path, p); line(-2.2f, -2f, -2.2f, 4.5f); line(2.2f, -2f, 2.2f, 4.5f)
            }
            "camera" -> {
                roundRect(-9.5f, -6f, 9.5f, 7.5f, 3f)
                line(-3.5f, -6f, -2f, -9f); line(3.5f, -6f, 2f, -9f); line(-2f, -9f, 2f, -9f)
                c.drawCircle(cx, cy + 0.8f * u, 3.6f * u, p); dot(6.8f, -3.2f, 1.1f, accent)
            }
            "tap" -> {
                c.drawCircle(cx, cy, 3f * u, p)
                c.drawCircle(cx, cy, 7f * u, Paint(p).apply { strokeWidth = strokePx * 0.8f })
                dot(0f, 0f, 1.4f, accent)
            }
            "wake" -> {
                c.drawCircle(cx, cy, 4.2f * u, p)
                for (i in 0 until 8) {
                    val a = i * PI.toFloat() / 4f
                    line(7f * cos(a), 7f * sin(a), 9.5f * cos(a), 9.5f * sin(a))
                }
            }
            "crash" -> {
                val path = Path()
                path.moveTo(cx + 2f * u, cy - 9.5f * u); path.lineTo(cx - 5f * u, cy + 1f * u)
                path.lineTo(cx - 0.5f * u, cy + 1f * u); path.lineTo(cx - 2f * u, cy + 9.5f * u)
                path.lineTo(cx + 5f * u, cy - 1f * u); path.lineTo(cx + 0.5f * u, cy - 1f * u)
                path.close(); c.drawPath(path, p)
            }
            "skip" -> {
                val path = Path()
                path.moveTo(cx - 7f * u, cy - 6f * u); path.lineTo(cx + 2f * u, cy)
                path.lineTo(cx - 7f * u, cy + 6f * u); path.close(); c.drawPath(path, fill)
                line(6.5f, -6f, 6.5f, 6f, Paint(p).apply { strokeWidth = strokePx * 1.4f })
            }
            "clean" -> {
                // 橡皮擦：斜块加底线
                c.save(); c.rotate(-24f, cx, cy)
                roundRect(-8f, -4.5f, 6f, 4.5f, 2f); line(1f, -4.5f, 1f, 4.5f)
                c.restore(); line(-8.5f, 9f, 8.5f, 9f)
            }
            "gear" -> {
                c.drawCircle(cx, cy, 3.4f * u, p)
                val w = Paint(p).apply { strokeWidth = strokePx * 1.7f }
                for (i in 0 until 8) {
                    val a = i * PI.toFloat() / 4f
                    line(6.4f * cos(a), 6.4f * sin(a), 9.2f * cos(a), 9.2f * sin(a), w)
                }
                c.drawCircle(cx, cy, 6.4f * u, Paint(p).apply { strokeWidth = strokePx * 0.9f })
            }
            "import" -> {
                line(0f, -9f, 0f, 3f); line(-4.5f, -1f, 0f, 3.5f); line(4.5f, -1f, 0f, 3.5f)
                val path = Path()
                path.moveTo(cx - 8.5f * u, cy + 2f * u); path.lineTo(cx - 8.5f * u, cy + 7f * u)
                path.quadTo(cx - 8.5f * u, cy + 9.5f * u, cx - 6f * u, cy + 9.5f * u)
                path.lineTo(cx + 6f * u, cy + 9.5f * u)
                path.quadTo(cx + 8.5f * u, cy + 9.5f * u, cx + 8.5f * u, cy + 7f * u)
                path.lineTo(cx + 8.5f * u, cy + 2f * u); c.drawPath(path, p)
            }
            "guard" -> {
                roundRect(-9.5f, -5f, 9.5f, 5f, 5f); dot(-4.5f, 0f, 3f, accent)
            }
            "guard-off" -> { roundRect(-9.5f, -5f, 9.5f, 5f, 5f); dot(4.5f, 0f, 3f) }
            "bars" -> {
                val hs = floatArrayOf(3f, 6f, 9f, 12f)
                for ((i, hh) in hs.withIndex()) {
                    val x = -7.5f + i * 5f
                    line(x, 7f, x, 7f - hh, Paint(if (i < 3) accentPaint() else p)
                        .apply { strokeWidth = strokePx * 1.6f })
                }
            }
            "bell", "bell-eye" -> {
                val path = Path()
                path.moveTo(cx - 7f * u, cy + 6f * u)
                path.quadTo(cx - 7f * u, cy - 6f * u, cx, cy - 7.5f * u)
                path.quadTo(cx + 7f * u, cy - 6f * u, cx + 7f * u, cy + 6f * u)
                path.close(); c.drawPath(path, p)
                dot(0f, -9.2f, 1.4f); dot(0f, 9f, 1.8f, if (kind == "bell-eye") accent else color)
                if (kind == "bell-eye") dot(0f, 0f, 2f, accent)
            }
            "battery" -> {
                roundRect(-10f, -5f, 8f, 5f, 2.5f); line(10.5f, -2f, 10.5f, 2f)
                fill.color = accent
                c.drawRoundRect(RectF(cx - 8f * u, cy - 3f * u, cx + 1f * u, cy + 3f * u), 1.5f * u, 1.5f * u, fill)
                fill.color = color
            }
            "sparkle" -> {
                val path = Path()
                path.moveTo(cx, cy - 9.5f * u)
                path.quadTo(cx + 1.5f * u, cy - 1.5f * u, cx + 9.5f * u, cy)
                path.quadTo(cx + 1.5f * u, cy + 1.5f * u, cx, cy + 9.5f * u)
                path.quadTo(cx - 1.5f * u, cy + 1.5f * u, cx - 9.5f * u, cy)
                path.quadTo(cx - 1.5f * u, cy - 1.5f * u, cx, cy - 9.5f * u)
                c.drawPath(path, p); dot(0f, 0f, 1.6f, accent)
            }
            "clock" -> {
                c.drawCircle(cx, cy + 1f * u, 7.5f * u, p)
                line(0f, 1f, 0f, -3.5f); line(0f, 1f, 3.5f, 2.5f)
                line(-7f, -8.5f, -4.5f, -6f); line(7f, -8.5f, 4.5f, -6f)
            }
            "accessibility" -> {
                dot(0f, -7.5f, 2.2f, accent)
                line(-7.5f, -3f, 7.5f, -3f); line(0f, -3f, 0f, 3f)
                line(0f, 3f, -5f, 9.5f); line(0f, 3f, 5f, 9.5f)
            }
            "island" -> {
                roundRect(-10.5f, -5f, 10.5f, 5f, 5f); dot(-5.5f, 0f, 2.6f, accent); dot(3f, 0f, 1.2f)
            }
            "power" -> {
                val arc = Path()
                arc.addArc(RectF(cx - 7.5f * u, cy - 6.5f * u, cx + 7.5f * u, cy + 8.5f * u), -55f, 290f)
                c.drawPath(arc, p); line(0f, -9.5f, 0f, -2f)
            }
            "panel" -> {
                // 长按页：胶囊面板加把手
                roundRect(-8f, -9.5f, 8f, 9.5f, 4f)
                line(-3f, -6f, 3f, -6f, Paint(p).apply { strokeWidth = strokePx * 1.3f })
                dot(-4f, 0f, 2.4f, accent); line(0.5f, -1.5f, 5.5f, -1.5f); line(0.5f, 2f, 4f, 2f)
                line(-5f, 6.5f, 5f, 6.5f)
            }
            "stop" -> { fill.color = color
                c.drawRoundRect(RectF(cx - 6f * u, cy - 6f * u, cx + 6f * u, cy + 6f * u), 2f * u, 2f * u, fill) }
            "search" -> {
                c.drawCircle(cx - 1.5f * u, cy - 1.5f * u, 6.5f * u, p)
                line(3.5f, 3.5f, 8.5f, 8.5f, Paint(p).apply { strokeWidth = strokePx * 1.3f })
            }
            "check" -> { val w = Paint(p).apply { strokeWidth = strokePx * 1.5f }
                line(-7f, 0.5f, -2f, 5.5f, w); line(-2f, 5.5f, 7.5f, -5.5f, w) }
            "new-talk" -> { line(-6f, -3f, 0f, 3f); line(6f, -3f, 0f, 3f); dot(0f, -7.5f, 1.8f, accent) }
            "download" -> { line(0f, -8f, 0f, 3f); line(-5f, -2f, 0f, 3f); line(5f, -2f, 0f, 3f)
                line(-8f, 5f, -8f, 9f); line(-8f, 9f, 8f, 9f); line(8f, 9f, 8f, 5f) }
            // 拼错名字不许安静空钮:画个问号形并记一次日志,真机一眼看得出
            else -> {
                if (unknownIcons.add(kind)) RunLog.w("图标", "未知图标名 " + kind + ",画了警示形,不是空钮")
                c.drawCircle(cx, cy, 8.5f * u, p); line(0f, -4f, 0f, 2f); dot(0f, 5f, 1.4f)
            }
        }
    }
}

/**
 * 纯图标钮的唯一造法（收官段）：视觉零文字，contentDescription 必填
 * （没标签的纯图标对读屏就是一颗没名字的钮）。触控区由调用方给，
 * 苹果仓库的地板是 44dp，图标本身 24dp 上下。黑图标压黄底时黄点
 * 跟着变黑，不然黄底上黄笔迹看不见。
 */
fun iconOnlyButton(
    ctx: Context, icon: String, description: String,
    fill: Int = NailongColors.GLASS_FILL, fg: Int = NailongColors.TEXT,
    iconDp: Int = 24, radiusDp: Int = 999, stroke: Int = NailongColors.BORDER_SOFT
): android.widget.Button {
    val b = android.widget.Button(ctx)
    b.text = ""
    b.contentDescription = description
    b.isAllCaps = false
    // s250：中性玻璃钮走液态玻璃透镜；黄/红等实色钮保持平涂（突出动作不进玻璃）
    b.background = rippleOf(
        if (fill == NailongColors.GLASS_FILL)
            liquidGlassBg(ctx, ctx.dp(radiusDp).toFloat(), fill, stroke)
        else roundedBg(fill, ctx.dp(radiusDp).toFloat(), stroke, ctx.dp(1)))
    b.setPadding(0, 0, 0, 0)
    b.minWidth = ctx.dp(44); b.minimumWidth = ctx.dp(44)   // 苹果触控地板44
    b.minHeight = ctx.dp(44); b.minimumHeight = ctx.dp(44)
    b.stateListAnimator = null
    setButtonIcon(b, icon, fg, iconDp)
    return b
}

fun setButtonIcon(b: android.widget.Button, icon: String, fg: Int, iconDp: Int = 24) {
    val ctx = b.context
    val accent = if (fg == android.graphics.Color.BLACK) android.graphics.Color.BLACK
        else NailongColors.YELLOW
    // 图标挂按钮前景层,绝不挂文字的 compound drawable。2026-12-21
    // 真机实证:compound drawable 贴左内边距画,gravity 管不到它,空文字
    // 时每颗钮都左偏 (按钮宽-图标宽)/2——长按页偏 11.5-18.5dp,主页黄
    // 大钮偏到贴边。前景层边界是整颗按钮,LineIcon 借边界中心、尺寸
    // 还是自己那份,多大容器都居中;触摸区一直是整颗按钮,没跟着图标走
    b.setCompoundDrawables(null, null, null, null)
    b.foreground = LineIcon(icon, fg, ctx.dp(iconDp),
        1.7f * ctx.resources.displayMetrics.density, accent)
}
