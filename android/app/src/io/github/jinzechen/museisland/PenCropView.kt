package io.github.jinzechen.museisland

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Region
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * 一支笔圈住（ ，用户拍板：不要矩形框，不要四个把手）。
 *
 * 旧 CropSelectView 三个病一起犯：面板 elevation 12dp 压着圈选层吃光触摸，
 * 人锁在里面左右推上滑返回全退不出来；冻结帧是唤醒时的旧图，13:32 圈着
 * 13:05 的画面；整图拉伸进会话窗内容区再压 65% 暗，细节全糊。这个文件把
 * 三条链都从结构上拆掉，不是调参数：
 *
 * 1. 进圈选先隐身再现截。面板 INVISIBLE 后不绘制也不收触摸，岛和边缘光
 *    一起藏干净，等合成器画完才截，所以冻结帧里不可能烧进旧岛旧字幕。
 *    类型上笔圈只收 AssistCapture.Capture，唤醒旧图和旧树都塞不进来。
 * 2. 冻结帧按物理屏 1:1 盖回去。学 Encircle / Orca（都 Apache-2.0，坐标
 *    映射改写自它们的做法）：先算物理屏在这个 View 坐标系里的矩形，单一
 *    比例等比画，绝不用独立的 scaleX/scaleY。HyperOS 把会话窗内缩多少都
 *    不影响正确性，几何四组数每次进圈选都进日志，真机一跑就知道真实内缩。
 * 3. 圈选是独占状态，退路永远在。状态机只在 PenCropController 一处，
 *    取消钮、返回键/手势、无操作自动撤层三条独立退路走同一个 exit()；
 *    触摸区按系统手势 insets 让出四边，边缘手势不被圈选层吃；每次进出都
 *    按 tag 扫 outer 清孤儿层，叠层残留活不过一次状态切换。
 *
 * 笔本身：强调黄光晕加暖白芯（守三色，不彩虹），没闭合的弧也算一圈，画太小
 * 当点选并明说，包围盒外扩 16dp 裁剪免得圈边上的字被切碎，重画一笔直接
 * 替换上一圈，没有微调这回事。圈外压暗用 clipOutPath 一次画完（拼四块
 * 矩形会在像素中间留亮缝，Circle to Share 注释写过，GPL 只学这个事实），
 * 圈内原图原亮度，一个像素的遮罩都不加。
 */
class PenCropView(ctx: Context, private val frame: AssistCapture.Capture) : View(ctx) {

    /** 一圈的结果。crop 是裁剪用的包围盒（已外扩、已夹进截图），其余给日志和提示。 */
    data class Selection(val cropInBitmap: Rect, val pointSelect: Boolean,
                         val closed: Boolean, val strokePoints: Int,
                         val polygon: List<PointF> = emptyList())

    private val bmp: Bitmap = frame.bitmap
    private val d = resources.displayMetrics.density
    private val bmpPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val dimPaint = Paint()
    private val glowPaint = penPaint(0x66FFD60A, 15f)
    private val midPaint = penPaint(0xFFFFD60A.toInt(), 6f)
    private val corePaint = penPaint(0xFFFFF3C4.toInt(), 2.6f)

    private fun penPaint(color: Int, dpWidth: Float) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color; style = Paint.Style.STROKE
        strokeWidth = dpWidth * d; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
    }

    // 笔迹存在截图像素坐标里：窗口怎么内缩、View 多大，裁剪坐标都不漂
    private val pts = ArrayList<PointF>()
    private var drawing = false
    private var activePointer = -1
    var selection: Selection? = null; private set

    var onStrokeStart: (() -> Unit)? = null
    var onStrokeEnd: ((Selection?) -> Unit)? = null
    var onCancelGesture: ((CropGestures.Cancel) -> Unit)? = null

    // 取消手势和画圈共用一次轨迹（第 3 段）：View 坐标的起手、路程、时长
    private var downAt = 0L
    private var startVX = 0f; private var startVY = 0f
    private var lastVX = 0f; private var lastVY = 0f
    private var pathPx = 0f

    // ---- 1:1 映射 ----
    private var scale = 1f
    private var originX = 0f
    private var originY = 0f
    private var mapKey = ""

    private fun ensureMapping() {
        if (width == 0 || height == 0) return
        val loc = IntArray(2); getLocationOnScreen(loc)
        var physW = 0; var physH = 0
        try {
            val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            if (Build.VERSION.SDK_INT >= 30) {
                val b = wm.currentWindowMetrics.bounds; physW = b.width(); physH = b.height()
            } else {
                val m = android.util.DisplayMetrics()
                @Suppress("DEPRECATION") wm.defaultDisplay.getRealMetrics(m)
                physW = m.widthPixels; physH = m.heightPixels
            }
        } catch (e: Exception) { Log.w(TAG, "physical bounds", e) }
        val key = "$width/$height/${loc[0]}/${loc[1]}/$physW/$physH"
        if (key == mapKey) return
        mapKey = key
        // Orca 的护栏：物理宽高比和截图差太多就判定指标不可信，退回 View 尺寸
        val trustworthy = physW > 0 && physH > 0 &&
            abs(physW.toFloat() / physH - bmp.width.toFloat() / bmp.height) <= 0.05f
        val dstW: Float; val dstH: Float; val dstX: Float; val dstY: Float
        if (trustworthy) {
            dstW = physW.toFloat(); dstH = physH.toFloat()
            dstX = -loc[0].toFloat(); dstY = -loc[1].toFloat()
        } else {
            dstW = width.toFloat(); dstH = height.toFloat(); dstX = 0f; dstY = 0f
        }
        scale = min(dstW / bmp.width, dstH / bmp.height)
        originX = dstX + (dstW - bmp.width * scale) / 2f
        originY = dstY + (dstH - bmp.height * scale) / 2f
        RunLog.i("笔圈", "几何 物理" + physW + "x" + physH + " 截图" + bmp.width + "x" + bmp.height +
            " View" + width + "x" + height + " locationOnScreen(" + loc[0] + "," + loc[1] +
            ") scale=" + String.format("%.4f", scale) + " origin(" + originX.toInt() + "," +
            originY.toInt() + ")" + (if (trustworthy) "" else " 物理指标不可信已退回View尺寸"))
    }

    private fun toBitmap(x: Float, y: Float) = PointF(
        ((x - originX) / scale).coerceIn(0f, bmp.width.toFloat()),
        ((y - originY) / scale).coerceIn(0f, bmp.height.toFloat()))

    /** 当前选区在这个 View 里的矩形，给确认条避让用。 */
    fun selectionRectInView(): RectF? {
        val s = selection ?: return null
        ensureMapping()
        val r = s.cropInBitmap
        return RectF(originX + r.left * scale, originY + r.top * scale,
            originX + r.right * scale, originY + r.bottom * scale)
    }

    fun clearStroke() {
        pts.clear(); drawing = false; selection = null; invalidate()
    }

    // ---- 绘制 ----
    override fun onDraw(c: Canvas) {
        ensureMapping()
        c.save()
        c.translate(originX, originY); c.scale(scale, scale)
        c.drawBitmap(bmp, 0f, 0f, bmpPaint)
        val sel = selection
        when {
            drawing || sel == null -> {
                // 没选之前只压 18%：看得出画面定住了，又不挡细节
                dimPaint.color = 0x2E000000
                c.drawRect(0f, 0f, bmp.width.toFloat(), bmp.height.toFloat(), dimPaint)
            }
            else -> {
                // 圈外 45%，圈内原亮度。clipOut 一次画完，不拼四块留亮缝
                dimPaint.color = 0x73000000
                c.save()
                val clipped = try {
                    c.clipOutPath(selectionPath(sel)); true
                } catch (e: Exception) { false }
                if (!clipped) {
                    // 老硬件画布不给 clipOutPath 时退到包围盒外压暗，还是只画圈外
                    val r = sel.cropInBitmap
                    c.clipOutRect(r.left, r.top, r.right, r.bottom)
                }
                c.drawRect(0f, 0f, bmp.width.toFloat(), bmp.height.toFloat(), dimPaint)
                c.restore()
            }
        }
        if (pts.size >= 2 || sel?.pointSelect == true) {
            val path = if (sel?.pointSelect == true && !drawing) selectionPath(sel)
                else strokePath(close = sel != null && !drawing)
            c.drawPath(path, glowPaint); c.drawPath(path, midPaint); c.drawPath(path, corePaint)
        } else if (pts.size == 1) {
            c.drawCircle(pts[0].x, pts[0].y, 7f * d, glowPaint)
            c.drawCircle(pts[0].x, pts[0].y, 3f * d, corePaint)
        }
        c.restore()
    }

    /** 中点二次贝塞尔平滑：笔迹跟手但不带采样锯齿。 */
    private fun strokePath(close: Boolean): Path {
        val p = Path()
        if (pts.isEmpty()) return p
        p.moveTo(pts[0].x, pts[0].y)
        for (i in 1 until pts.size) {
            val a = pts[i - 1]; val b = pts[i]
            p.quadTo(a.x, a.y, (a.x + b.x) / 2f, (a.y + b.y) / 2f)
        }
        p.lineTo(pts.last().x, pts.last().y)
        // 没闭合也算一圈：松手后笔迹自己收口，圈内亮起来，用户不用画严实
        if (close) p.close()
        return p
    }

    private fun selectionPath(sel: Selection): Path {
        if (sel.polygon.size >= 3) return Path().apply {
            sel.polygon.forEachIndexed { i, pt ->
                if (i == 0) moveTo(pt.x, pt.y) else lineTo(pt.x, pt.y)
            }
            close()
        }
        return strokePath(close = true)
    }

    // ---- 触摸：一根手指一支笔，第二根手指不接管（双指缩放是第二步，先别把手势写复杂） ----
    override fun onTouchEvent(e: MotionEvent): Boolean {
        ensureMapping()
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                // 重画直接替换：新一笔落下，上一圈当场作废，不用先点清除
                pts.clear(); selection = null; drawing = true
                activePointer = e.getPointerId(0)
                downAt = e.eventTime; startVX = e.x; startVY = e.y
                lastVX = e.x; lastVY = e.y; pathPx = 0f
                pts.add(toBitmap(e.x, e.y))
                parent?.requestDisallowInterceptTouchEvent(true)
                onStrokeStart?.invoke(); invalidate()
            }
            MotionEvent.ACTION_MOVE -> {
                if (!drawing) return true
                val idx = e.findPointerIndex(activePointer)
                if (idx < 0) return true
                // 历史采样点一起收，120Hz 上笔迹才不丢弯
                for (h in 0 until e.historySize) {
                    track(e.getHistoricalX(idx, h), e.getHistoricalY(idx, h))
                    addPoint(toBitmap(e.getHistoricalX(idx, h), e.getHistoricalY(idx, h)))
                }
                track(e.getX(idx), e.getY(idx))
                addPoint(toBitmap(e.getX(idx), e.getY(idx)))
                invalidate()
            }
            MotionEvent.ACTION_UP -> {
                if (!drawing) return true
                drawing = false
                track(e.x, e.y)
                // 先判取消再判圈：快速直甩（左/右/上）是取消，弯路才是圈。
                // 判定全在 CropGestures 一处，方向常量不许在别处抄
                val cancel = CropGestures.cancelOf(
                    startVX / d, startVY / d, (e.x - startVX) / d, (e.y - startVY) / d,
                    pathPx / d, e.eventTime - downAt, width / d)
                if (cancel != null) {
                    pts.clear(); selection = null
                    performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    invalidate(); onCancelGesture?.invoke(cancel)
                    return true
                }
                selection = finalizeSelection()
                // 没围住给明确反馈(HIG feedback),笔迹留场重画
                performHapticFeedback(if (selection == null &&
                    android.os.Build.VERSION.SDK_INT >= 30)
                    HapticFeedbackConstants.REJECT else HapticFeedbackConstants.VIRTUAL_KEY)
                invalidate(); onStrokeEnd?.invoke(selection)
            }
            MotionEvent.ACTION_CANCEL -> {
                // 系统把手势收走（边缘返回之类）：这一笔丢掉，不留半截选区，
                // 退不退圈选由返回那条路决定，这里不自作主张
                drawing = false; pts.clear(); selection = null
                invalidate(); onStrokeEnd?.invoke(null)
            }
        }
        return true
    }

    private fun track(x: Float, y: Float) {
        pathPx += hypot(x - lastVX, y - lastVY); lastVX = x; lastVY = y
    }

    private fun addPoint(p: PointF) {
        val last = pts.lastOrNull()
        if (last == null || hypot(p.x - last.x, p.y - last.y) >= 2f * d) pts.add(p)
    }

    private fun finalizeSelection(): Selection? {
        if (pts.isEmpty()) return null
        var l = Float.MAX_VALUE; var t = Float.MAX_VALUE
        var r = -Float.MAX_VALUE; var b = -Float.MAX_VALUE
        for (p in pts) { l = min(l, p.x); t = min(t, p.y); r = max(r, p.x); b = max(b, p.y) }
        // s168点选:圆多边形同走蒙版,只取圈内
        if (r - l < 24f * d && b - t < 24f * d) {
            var cx = (l + r) / 2f; var cy = (t + b) / 2f
            val half = 56f * d
            cx = cx.coerceIn(half, max(half, bmp.width - half))
            cy = cy.coerceIn(half, max(half, bmp.height - half))
            val poly = (0 until 24).map { i ->
                val a = i * Math.PI * 2 / 24
                PointF(cx + (half * kotlin.math.cos(a)).toFloat(),
                    cy + (half * kotlin.math.sin(a)).toFloat())
            }
            val rect = Rect(floor(cx - half).toInt(), floor(cy - half).toInt(),
                ceil(cx + half).toInt(), ceil(cy + half).toInt())
            rect.intersect(0, 0, bmp.width, bmp.height)
            return Selection(rect, pointSelect = true, closed = false,
                strokePoints = pts.size, polygon = poly)
        }
        // s168一圈触发:绕质心累计扫掠角判真围住,首尾不严合自动补全弦。
        // 旧门槛首尾距一票否决,日志7笔面积比0.63-0.92全被拒,须画两圈。
        val cx = pts.map { it.x }.average().toFloat()
        val cy = pts.map { it.y }.average().toFloat()
        var sweep = 0.0; var pathLen = 0f; var cut = pts.size
        var prevA = atan2((pts[0].y - cy).toDouble(), (pts[0].x - cx).toDouble())
        for (i in 1 until pts.size) {
            val a = atan2((pts[i].y - cy).toDouble(), (pts[i].x - cx).toDouble())
            var da = a - prevA
            while (da > Math.PI) da -= 2 * Math.PI
            while (da < -Math.PI) da += 2 * Math.PI
            sweep += da; prevA = a
            pathLen += hypot(pts[i].x - pts[i - 1].x, pts[i].y - pts[i - 1].y)
            if (cut == pts.size && abs(sweep) >= 2 * Math.PI) cut = i + 1 // 双圈截第一圈
        }
        val poly = ArrayList(pts.subList(0, cut))
        var pl = Float.MAX_VALUE; var pt = Float.MAX_VALUE
        var pr = -Float.MAX_VALUE; var pb = -Float.MAX_VALUE
        for (p in poly) { pl = min(pl, p.x); pt = min(pt, p.y); pr = max(pr, p.x); pb = max(pb, p.y) }
        var area2 = 0f
        for (i in poly.indices) {
            val a = poly[i]; val c = poly[(i + 1) % poly.size]
            area2 += a.x * c.y - c.x * a.y
        }
        val polyArea = abs(area2) / 2f
        val boxArea = (pr - pl) * (pb - pt)
        val gap = hypot(poly.first().x - poly.last().x, poly.first().y - poly.last().y)
        val sweepDeg = (abs(sweep) * 180 / Math.PI).toInt()
        val enclosed = sweepDeg >= 230 ||
            gap <= max(40f * d, min(pr - pl, pb - pt) * 0.5f)
        if (poly.size < 8 || !enclosed || pathLen < 80f * d ||
            pr - pl < 24f * d || pb - pt < 24f * d ||
            boxArea <= 0f || polyArea < boxArea * 0.12f) {
            RunLog.i("笔圈", "这一笔没围住,不传重画 点=" + poly.size +
                " 扫掠=" + sweepDeg + "度 路程dp=" + (pathLen / d).toInt() +
                " 框dp=" + ((pr - pl) / d).toInt() + "x" + ((pb - pt) / d).toInt() +
                " 首尾距dp=" + (gap / d).toInt() +
                " 面积比=" + if (boxArea > 0) String.format("%.2f", polyArea / boxArea) else "-")
            return null
        }
        // s168严格只取圈内:紧包围盒零外扩零补边,圈外透明不算内容
        val out = Rect(floor(pl).toInt(), floor(pt).toInt(), ceil(pr).toInt(), ceil(pb).toInt())
        if (!out.intersect(0, 0, bmp.width, bmp.height) || out.width() <= 8 || out.height() <= 8)
            return null
        RunLog.i("笔圈", "一圈触发 扫掠=" + sweepDeg + "度 首尾距dp=" + (gap / d).toInt() +
            " 截断点=" + cut + "/" + pts.size + " 框=" + out)
        return Selection(out, pointSelect = false, closed = true,
            strokePoints = poly.size, polygon = poly)
    }

    /** 贴边点选时整圈往屏里挪，不把圈压扁。 */
    private fun clampShift(r: Rect): Rect {
        if (r.left < 0) r.offset(-r.left, 0)
        if (r.top < 0) r.offset(0, -r.top)
        if (r.right > bmp.width) r.offset(bmp.width - r.right, 0)
        if (r.bottom > bmp.height) r.offset(0, bmp.height - r.bottom)
        r.intersect(0, 0, bmp.width, bmp.height)
        return r
    }

    companion object { private const val TAG = "IslandPenCrop" }
}

/**
 * 笔圈的独占状态机。Session 只提供宿主接口，隐身、现截、退路、孤儿自检
 * 全在这一处，免得状态散在 Session 各函数里又叠出孤儿层。
 *
 * 状态只有三个：IDLE / STEALTH（已隐身等现截）/ ACTIVE（冻结帧在场）。
 * generation 每次进出都涨，迟到的截图回调对不上号就自己丢掉——隐身途中
 * 用户按返回，截图回来时不许把圈选层又盖回去。
 */
class PenCropController(
    private val ctx: Context,
    private val host: Host
) {
    interface Host {
        fun cropOuter(): FrameLayout?
        fun cropGlow(): View?
        /** 面板/顶栏 INVISIBLE（不用 GONE，保 TextureView 的 surface），收键盘。通话一概不碰。 */
        fun hidePageChromeForCrop()
        /** 按隐身前的样子把面板/顶栏放回来。 */
        fun restorePageChromeAfterCrop()
        /** 确认了：用这一帧和这个框发分析。调用前圈选层已撤、面板已回来。 */
        fun cropAnalyze(frame: AssistCapture.Capture, crop: Rect, polygon: List<PointF>)
        fun cropTell(msg: String)
    }

    private enum class State { IDLE, STEALTH, ACTIVE }
    private var state = State.IDLE
    private var generation = 0
    private val h = Handler(Looper.getMainLooper())
    private var layer: FrameLayout? = null
    private var pen: PenCropView? = null
    private var glowHomeIndex = -1
    private var frame: AssistCapture.Capture? = null
    private var enteredAt = 0L
    // 系统手势区（四边），insets 到了就更新；没到之前先按 24dp 让，别一帧都不让
    private var gesture = Rect(dp(24), dp(24), dp(24), dp(24))


    val isActive: Boolean get() = state != State.IDLE
    fun describeState(): String = state.name

    private fun dp(v: Int): Int = (v * ctx.resources.displayMetrics.density).toInt()

    // ---------- 进 ----------
    fun open(why: String): Boolean {
        val outer = host.cropOuter()
        if (outer == null) { RunLog.i("笔圈", "进圈选失败：页面容器还没建好"); return false }
        if (state != State.IDLE) {
            RunLog.i("笔圈", "连点挡下：已经在" + state + "，why=" + why); return false
        }
        sweepOrphans("进圈选前自检")
        state = State.STEALTH
        val gen = ++generation
        enteredAt = System.currentTimeMillis()
        // 顺序是命：先隐身（面板、岛、光、键盘全走），再等合成器画干净，才截。
        // 岛先藏还有一层意思——字幕这时全无，冻结帧里烧不进旧句。
        IslandGate.setTempHidden(true, "笔圈隐身现截")
        host.hidePageChromeForCrop()
        host.cropGlow()?.visibility = View.INVISIBLE
        outer.requestLayout()
        RunLog.i("笔圈", "已隐身 why=" + why + " 通话=" + IslandState.inCallNow +
            "，等合成器画干净再现截（绝不复用唤醒旧图）")
        // 两帧 + 140ms：120Hz 上两帧才 17ms，HyperOS 合成没人验过，延时是余量。
        // 这段时间用户看到的是真原屏，不是卡顿，日志里单独记着对口径。
        outer.postOnAnimation {
            outer.postOnAnimation {
                h.postDelayed({
                    if (gen != generation || state != State.STEALTH) {
                        RunLog.i("笔圈", "隐身途中已被退出，截图不发了"); return@postDelayed
                    }
                    AssistCapture.captureFresh("笔圈") { f, err ->
                        if (gen != generation || state != State.STEALTH) {
                            RunLog.i("笔圈", "截图回来时人已经退了，这一帧丢掉"); return@captureFresh
                        }
                        if (f == null) {
                            state = State.IDLE
                            restoreChrome("现截失败原样回来")
                            host.cropTell(err ?: "原屏没截下来，我没拿旧画面糊弄你。")
                            RunLog.i("笔圈", "现截失败，面板原样回来：" + err)
                        } else showLayer(f)
                    }
                }, 140)
            }
        }
        return true
    }

    private fun showLayer(f: AssistCapture.Capture) {
        val outer = host.cropOuter() ?: run { state = State.IDLE; restoreChrome("容器没了"); return }
        frame = f
        val l = FrameLayout(ctx)
        l.tag = LAYER_TAG
        // 不铺不透明黑底：冻结帧本身盖满物理屏，黑底只会在内缩边上露黑框
        l.isClickable = true
        l.elevation = 0f
        l.setOnApplyWindowInsetsListener { _, insets ->
            try {
                if (Build.VERSION.SDK_INT >= 30) {
                    val g = insets.getInsets(android.view.WindowInsets.Type.systemGestures())
                    val m = insets.getInsets(android.view.WindowInsets.Type.mandatorySystemGestures())
                    // HyperOS 在会话窗里可能报 0，报 0 不等于手势不存在。
                    // 每边给个地板，宁可笔少起手 20dp，不拿用户的退路去赌
                    gesture = Rect(max(max(g.left, m.left), dp(20)),
                        max(max(g.top, m.top), dp(24)),
                        max(max(g.right, m.right), dp(20)),
                        max(max(g.bottom, m.bottom), dp(20)))
                    RunLog.i("笔圈", "系统手势区 左" + gesture.left + " 上" + gesture.top +
                        " 右" + gesture.right + " 下" + gesture.bottom +
                        "（触摸区整层，贴边那截系统先截、返回照样退圈选）")
                    outer.requestLayout()   // onComputeInsets 跟着布局重算
                }
            } catch (e: Exception) { Log.w(TAG, "gesture insets", e) }
            insets
        }
        val pv = PenCropView(ctx, f); pen = pv
        l.addView(pv, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))

        // 零按钮（第 3 段，用户定的）：「我选中的就是我要传给你的，不要
        // 多此一举」「取消键不要存在，左滑右滑上滑去代替」。取消/重画/
        // 分析/提示胶囊/通话浮条全删，圈选态只留原屏和笔迹。松手即传，
        // 甩手势取消，返回和两分钟无操作还是兜底退路。电平第 2 段已隐身。

        pv.onStrokeStart = { armIdleTimer() }
        pv.onCancelGesture = { cancel ->
            RunLog.i("笔圈", "手势取消圈选 | 手势=" + cancel + " 通话=" + IslandState.inCallNow)
            exit("手势取消:" + cancel)
        }
        pv.onStrokeEnd = { sel ->
            if (sel == null) {
                // 系统收走手势或这一笔没成形：留在圈选里重画，不弹任何东西
                armIdleTimer()
            } else {
                RunLog.i("笔圈", "松手即传 框=" + sel.cropInBitmap + " 点选=" + sel.pointSelect +
                    " 闭合=" + sel.closed + " 笔迹点=" + sel.strokePoints)
                confirm()
            }
        }

        layer = l
        outer.addView(l, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        // 边缘光圈选全程不出现（第 2 段，用户定的「话筒电平在圈选的
        // 过程当中不要出现」）：只记住老位置，退出时状态机摆界面再放回来
        host.cropGlow()?.let { g ->
            glowHomeIndex = outer.indexOfChild(g)
            g.visibility = View.INVISIBLE
        }
        outer.requestLayout()
        state = State.ACTIVE
        armIdleTimer()
        // 冻结帧不淡入：它和真原屏逐像素重合，淡入只会闪
        RunLog.i("笔圈", "冻结帧上屏 帧时刻=" + f.at + " 轮次=" + f.round +
            " 隐身到上屏" + (System.currentTimeMillis() - enteredAt) +
            "ms 面板不在场 岛隐身 通话=" + IslandState.inCallNow)
    }

    private fun confirm() {
        val f = frame; val sel = pen?.selection
        if (f == null || sel == null) {
            RunLog.i("笔圈", "松手时没有选区，干净退出不发空图")
            exit("确认无选区"); return
        }
        val rect = Rect(sel.cropInBitmap)
        RunLog.i("笔圈", "确认分析 框=" + rect + " 帧时刻=" + f.at + " 点选=" + sel.pointSelect)
        exit("松手即传")
        host.cropAnalyze(f, rect, sel.polygon)
    }

    // ---------- 退路：取消、返回、无操作、切网页、收起、挂断全走这一扇门 ----------
    fun exit(why: String): Boolean {
        if (state == State.IDLE) {
            // 状态说没在圈选，树里可能还有孤儿：照样扫一遍，不因为状态干净就信它
            return sweepOrphans("exit(" + why + ")时自检") > 0
        }
        val was = state
        state = State.IDLE
        generation++   // 在途的截图回调从此对不上号
        h.removeCallbacks(idleTimer)
        val outer = host.cropOuter()
        layer?.let { outer?.removeView(it) }
        layer = null; pen = null; frame = null
        val orphans = sweepOrphans("退出圈选时自检")
        restoreChrome("退圈选:" + why)
        RunLog.i("笔圈", "退圈选 why=" + why + " 原状态=" + was + " 在场" +
            (System.currentTimeMillis() - enteredAt) + "ms 顺手清孤儿层" + orphans +
            " 通话=" + IslandState.inCallNow)
        return true
    }

    /** 返回键/返回手势先退圈选。返回 true = 这一下我吃掉了，Session 别再收起。 */
    fun onBackPressed(): Boolean {
        if (state == State.IDLE) return false
        RunLog.i("笔圈", "返回键到了会话，圈选状态=" + state + "，先退圈选不收起页面")
        exit("返回键")
        return true
    }

    private val idleTimer = Runnable {
        if (state == State.ACTIVE) {
            RunLog.i("笔圈", "两分钟没人碰，自动撤层回面板（不依赖按钮的兜底退路）")
            exit("无操作自动撤层")
        }
    }
    private fun armIdleTimer() { h.removeCallbacks(idleTimer); h.postDelayed(idleTimer, 120_000) }

    private fun restoreChrome(why: String) {
        val outer = host.cropOuter()
        // 光线放回老位置，再放面板回来，Z 顺序和进圈选前一模一样
        host.cropGlow()?.let { g ->
            g.visibility = View.VISIBLE
            if (outer != null && glowHomeIndex >= 0 && outer.indexOfChild(g) != glowHomeIndex) {
                outer.removeView(g)
                outer.addView(g, min(glowHomeIndex, outer.childCount))
            }
        }
        glowHomeIndex = -1
        host.restorePageChromeAfterCrop()
        // 页面回来了字幕归页面：岛亮回来但 pagePresent 还在，它只留常态不展开
        IslandGate.setTempHidden(false, why)
        outer?.requestLayout()
    }

    /**
     * 孤儿层自检：按 tag 扫 outer，不只认 layer 记着的那层。
     * 旧代码 closeCrop 只撤最后一层，叠两层就剩一层吃触摸，重新长按成了
     * 唯一出口。五个点都调这里（onShow、进圈选、出圈选、切网页、收起），
     * 孤儿活不过一次状态切换。返回清掉的层数。
     */
    fun sweepOrphans(why: String): Int {
        val outer = host.cropOuter() ?: return 0
        var n = 0
        for (i in outer.childCount - 1 downTo 0) {
            val c = outer.getChildAt(i)
            if (c.tag == LAYER_TAG && c !== layer) { outer.removeView(c); n++ }
        }
        if (n > 0) {
            outer.requestLayout()
            RunLog.i("笔圈", "自检清掉孤儿圈选层" + n + "层 why=" + why + " 当前状态=" + state)
        }
        return n
    }

    /**
     * 圈选期间的触摸区：整层（第 3 段改）。
     *
     * 旧写法四边让出系统手势区，取消钮在场时那是对的；现在取消靠边缘
     * 起手的甩手势，起手带根本不在触摸区里的话手势永远到不了助手。
     * HyperOS 的全屏手势在输入层先截（探针量到的），贴边那截系统照样
     * 先拿走、返回照样退圈选；助手认的是 32dp 带里到得了手的那部分。
     */
    fun touchableRegion(): Region? {
        val l = layer ?: return null
        if (state != State.ACTIVE || l.width == 0) return null
        return Region(l.left, l.top, l.right, l.bottom)
    }

    companion object {
        private const val TAG = "IslandPenCrop"
        const val LAYER_TAG = "museisland-pen-crop"
    }
}
