package com.nailong.shell

import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.view.View
import kotlin.math.log10
import kotlin.math.max

/**
 * 话筒能量条（收官段）：玻璃胶囊里一束液态光，和整屏流光同一套语言
 * （预览 6A）。每个采样点仍是一个时间窗口的真峰值，峰值决定光带多厚。
 *
 * 它和整屏光圈是两样东西。条管精确——你刚才哪句响、哪句停，扫一眼能
 * 读；光管氛围和在场。旧版这里画的是 16 根频段柱加绿点，没样本还剩
 * 一排点装活着，整段删了。
 *
 * 信号的实话：电平桥现在每 33ms 送一包 AnalyserNode 的 RMS，不是
 * PCM 样本。所以这里一根线 = 80ms 窗口里收到的 RMS 包的最大值，
 * dBFS 对数映射到高度（−55dB 以下收平、0dB 满高），上升不平滑，
 * 相邻线差很多就是真峰的样子，别修圆。哪天桥上带了窗口真峰值，
 * [pushPeak] 直接接，画法不用动。
 *
 * 三种静一眼分得开且零文字：静默是一线极淡流光（连着，在等你），
 * 没样本是灰虚线，静音是平线加斜杠麦图标。
 * 奶龙说话时你的话筒没声，条就该是平的——它的声音不许进你的条。
 */
class WaveformView(ctx: Context) : View(ctx), FrameClock.Ticker {

    companion object {
        const val WINDOW_MS = 80L
        private const val MAX_LINES = 160
        private const val STALE_MS = 600L     // 包停这么久算没样本，不拿旧峰糊弄

        // 历史全会话一份：面板里的条和圈选时浮着的条是同一条，面板隐身
        // 换个地方显示，刚才说的话的峰不许凭空消失。入账按包计数去重，
        // 两个 View 同时在场也不会把同一包算两次。
        private val lines = ArrayDeque<Line>()
        private var windowStart = 0L
        private var windowPeak = 0f
        private var windowHasSample = false
        private var lastPacketCount = -1L
        private var externalPeakAt = 0L
    }

    /** 一根线：窗口峰值的 dBFS 映射结果 0..1；-1 表示那个窗口没样本。 */
    private class Line(val level: Float)

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
    private val basePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var stateKey = ""

    init { isClickable = false; isFocusable = false; contentDescription = "你的话筒电平" }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); FrameClock.register(this) }
    override fun onDetachedFromWindow() { FrameClock.unregister(this); super.onDetachedFromWindow() }
    override fun frameView(): View = this

    /** 桥以后带 PCM 窗口峰值时走这里（0..1 线性幅度），优先级高于 RMS 包。 */
    fun pushPeak(amplitude: Float) {
        externalPeakAt = System.currentTimeMillis()
        ingest(amplitude.coerceIn(0f, 1f), externalPeakAt)
    }

    fun clearHistory() {
        lines.clear(); windowStart = 0L; windowPeak = 0f; windowHasSample = false; invalidate()
    }

    override fun onFrame(nowMs: Long, dtMs: Long): Boolean {
        val now = System.currentTimeMillis()
        // 新包才入账：按包计数去重，同一包不许在两个窗口里各算一次
        val packets = AudioLevels.packets
        if (packets != lastPacketCount && now - externalPeakAt > 500) {
            lastPacketCount = packets
            if (AudioLevels.fresh(now)) {
                // 两路真电平取响的那路:只吃麦时,奶龙说话、你听着,条就
                // 只剩一根细线(19:02 真机)。静音只掐麦那路,远端照亮
                val mic = if (NailongPhase.micMuted) 0f else
                    if (AudioLevels.micPeak > 0f) AudioLevels.micPeak else AudioLevels.micRms
                val rem = if (AudioLevels.remotePeak > 0f) AudioLevels.remotePeak
                    else AudioLevels.remoteRms
                ingest(max(mic, rem), now)
            }
        }
        rollWindow(now)
        invalidate()
        // 通话里包一直来就一直跟帧；彻底没包时 FrameClock 自己降频检查
        return AudioLevels.fresh(now) || now - AudioLevels.lastAt < STALE_MS
    }

    private fun ingest(amplitude: Float, now: Long) {
        if (windowStart == 0L) windowStart = now
        rollWindow(now)
        if (NailongPhase.holdOn) {
            windowHasSample = true
            return
        }
        windowPeak = max(windowPeak, amplitude)
        windowHasSample = true
    }

    private fun rollWindow(now: Long) {
        if (windowStart == 0L) return
        var guard = 0
        while (now - windowStart >= WINDOW_MS && guard++ < 40) {
            lines.addLast(Line(if (windowHasSample) dbToLevel(windowPeak) else -1f))
            while (lines.size > MAX_LINES) lines.removeFirst()
            windowStart += WINDOW_MS
            windowPeak = 0f; windowHasSample = false
        }
        if (now - windowStart >= WINDOW_MS) windowStart = now   // 藏了很久回来，别补一屏空线
    }

    /** −55dBFS 以下收平，0dB 满高。RMS 的人声约 −26dB，落在大半高，真机听着微调只动这里。 */
    private fun dbToLevel(amplitude: Float): Float {
        if (amplitude <= 0.0018f) return 0f
        val db = 20f * log10(amplitude)
        return ((db + 55f) / 55f).coerceIn(0f, 1f)
    }

    private enum class BarState { LIVE, MUTED, NO_SAMPLE }

    private fun barState(now: Long): BarState {
        // 没信号稳定灰着:旧版包停 600ms 翻灰、来一包翻回流光,hidden
        // 节流 1Hz 时一亮一亮,用户读到的是「它在听」。判定在 WavePolicy
        val zero = if (AudioLevels.zeroSince > 0) now - AudioLevels.zeroSince else 0L
        return when (WavePolicy.state(AudioLevels.everSeen, now - AudioLevels.lastAt,
                zero, NailongPhase.holdOn, FocusNotif.callMicDead)) {
            WavePolicy.State.NO_SIGNAL -> BarState.NO_SAMPLE
            WavePolicy.State.MUTED -> BarState.MUTED
            WavePolicy.State.LIVE -> BarState.LIVE
        }
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        if (w <= 0 || h <= 0) return
        val now = System.currentTimeMillis()
        val state = barState(now)
        val d = resources.displayMetrics.density
        if (state.name != stateKey) {
            stateKey = state.name
            RunLog.i("通话", "能量条状态：" + state + " packets=" + AudioLevels.packets + " 麦RMS=" + AudioLevels.micRms + " 下行RMS=" + AudioLevels.remoteRms + " 麦没信号=" + FocusNotif.callMicDead)
        }
        // 玻璃胶囊（预览 6A）：光圈那束光的液态版装在里面，同色同材质。
        // 控件零文字——旧版「你的话筒电平」标签行删了，状态靠形态说：
        // 没样本灰虚线，静音平线加斜杠麦，安静一线极淡流光
        val capsule = android.graphics.RectF(1f * d, 4f * d, w - 1f * d, h - 4f * d)
        val radius = capsule.height() / 2f
        basePaint.color = 0xB3141418.toInt()
        basePaint.style = Paint.Style.FILL
        c.drawRoundRect(capsule, radius, radius, basePaint)
        basePaint.style = Paint.Style.STROKE
        basePaint.color = NailongColors.BORDER_SOFT
        basePaint.strokeWidth = 1f * d
        c.drawRoundRect(capsule, radius, radius, basePaint)
        basePaint.style = Paint.Style.FILL
        val cy = capsule.centerY()
        val half = capsule.height() / 2f - 3f * d
        val x0 = capsule.left + 14f * d
        val x1 = capsule.right - 14f * d

        if (state == BarState.NO_SAMPLE) {
            basePaint.color = NailongColors.withAlpha(NailongColors.BASELINE_GRAY, 150)
            basePaint.strokeWidth = 1.2f * d
            basePaint.style = Paint.Style.STROKE
            basePaint.pathEffect = DashPathEffect(floatArrayOf(6f * d, 5f * d), 0f)
            c.drawLine(x0, cy, x1, cy, basePaint)
            basePaint.pathEffect = null; basePaint.style = Paint.Style.FILL
            return
        }
        if (state == BarState.MUTED) {
            basePaint.color = NailongColors.withAlpha(NailongColors.WARM_WHITE, 70)
            c.drawRoundRect(android.graphics.RectF(x0, cy - 0.8f * d, x1, cy + 0.8f * d),
                d, d, basePaint)
            val mic = LineIcon("mic-off", NailongColors.TEXT_SEC, (20 * d).toInt(), 1.6f * d)
            mic.setBounds((w / 2 - 10 * d).toInt(), (cy - 10 * d).toInt(),
                (w / 2 + 10 * d).toInt(), (cy + 10 * d).toInt())
            mic.draw(c)
            return
        }

        // 液态光带：每个采样点还是 80ms 窗口的真峰值（数据一个没编），
        // 只是不再画成竖线排——峰值决定光带在那儿多厚，平滑连接成一束。
        // 没样本的窗口厚度收成基线，不补假峰
        val current = if (windowHasSample) dbToLevel(windowPeak) else 0f
        val want = 56
        val raw = (lines.takeLast(want - 1).map { if (it.level < 0f) 0f else it.level } + current)
        val vals = ArrayList<Float>()
        repeat(want - raw.size) { vals.add(0f) }
        vals.addAll(raw)
        val smooth = vals.indices.map { i ->
            (vals[maxOf(0, i - 1)] + vals[i] * 2f + vals[minOf(vals.size - 1, i + 1)]) / 4f
        }
        val xs = smooth.indices.map { x0 + (x1 - x0) * it / (smooth.size - 1f) }
        fun thickness(v: Float, scale: Float) = max(1.1f * d, half * v * scale)

        val gradient = android.graphics.LinearGradient(x0, cy, x1, cy,
            GlowPalette.STOPS, null, android.graphics.Shader.TileMode.CLAMP)
        c.save()
        val clip = android.graphics.Path()
        clip.addRoundRect(capsule, radius, radius, android.graphics.Path.Direction.CW)
        c.clipPath(clip)
        // 辉光两层加本体一层：本体颜色最实，辉光只是它溢出来的光
        for ((scale, alpha) in listOf(1.55f to 46, 1.22f to 90, 1.0f to 225)) {
            val path = android.graphics.Path()
            // 上沿左到右（中点二次贝塞尔抹平），下沿右到左收口
            path.moveTo(xs[0], cy - thickness(smooth[0], scale))
            for (i in 1 until xs.size) {
                val mx = (xs[i - 1] + xs[i]) / 2f
                path.quadTo(xs[i - 1], cy - thickness(smooth[i - 1], scale),
                    mx, cy - thickness((smooth[i - 1] + smooth[i]) / 2f, scale))
            }
            path.lineTo(xs.last(), cy - thickness(smooth.last(), scale))
            path.lineTo(xs.last(), cy + thickness(smooth.last(), scale))
            for (i in xs.size - 1 downTo 1) {
                val mx = (xs[i - 1] + xs[i]) / 2f
                path.quadTo(xs[i], cy + thickness(smooth[i], scale),
                    mx, cy + thickness((smooth[i - 1] + smooth[i]) / 2f, scale))
            }
            path.close()
            linePaint.style = Paint.Style.FILL
            linePaint.shader = gradient
            linePaint.alpha = alpha
            c.drawPath(path, linePaint)
        }
        linePaint.shader = null; linePaint.alpha = 255
        // 芯：一条暖白细线走中心，声音大处更亮（按段画，亮度跟真电平）
        linePaint.style = Paint.Style.STROKE
        linePaint.strokeWidth = 1.6f * d
        for (i in 1 until xs.size) {
            linePaint.color = NailongColors.withAlpha(NailongColors.WARM_WHITE,
                (60 + 180 * smooth[i]).toInt().coerceIn(0, 240))
            c.drawLine(xs[i - 1], cy, xs[i], cy, linePaint)
        }
        c.restore()
    }

}
