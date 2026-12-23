package com.nailong.shell

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.Build
import android.provider.Settings
import android.view.MotionEvent
import android.view.RoundedCorner
import android.view.View
import kotlin.math.max

/**
 * 整屏光圈定版（2026-12-21 18:1x 用户亲口定：A 苹果整圈流光，
 * 预览 6A）。旧版三档随机抽整条退役——他挑了就是挑了，每次唤醒
 * 都是同一束光。光沿整圈边缘流动，颜色在边缘上走、亮处会挪位置，
 * 不是均匀描一圈边；界面本身还是黑白加奶龙黄，炫酷只给光，黄色
 * 在色环里有一站。能量条是同一束光的液态版（WaveformView 共用
 * [GlowPalette]）。
 */
object GlowTier {
    @Volatile var rolledAt = 0L; private set
    val current = 0   // 兼容旧日志口径，现在只有一档

    fun rollForWake(): Int {
        rolledAt = System.currentTimeMillis()
        RunLog.i("唤醒", "光圈=苹果整圈流光 ts=" + rolledAt +
            "（用户定的 A 档，不再随机抽档；正常音量就该看得见，安静留极淡底光）")
        return current
    }
}

/** 流光色环：蓝→紫→粉→橙→奶龙黄→青蓝。自己定的色，不取任何官方素材。 */
object GlowPalette {
    val STOPS = intArrayOf(
        0xFF2E6BFF.toInt(), 0xFF7B3CFF.toInt(), 0xFFFF2E8C.toInt(),
        0xFFFF7A1A.toInt(), 0xFFFFD60A.toInt(), 0xFF19B8FF.toInt(),
        0xFF2E6BFF.toInt())
}

/**
 * 整屏边缘光：会话窗最上层、盖过状态栏和挖孔区、不吃触摸。
 *
 * 画法按整屏光圈报告：AGSL RuntimeShader 算圆角矩形 SDF 加沿边参数，
 * 裁剪到边缘条带里才着色，屏幕中间一个像素都不算。收官段三处一起
 * 改（03 第 8 节）：电平换自适应噪声底加 dB 对数（AdaptiveLevel），
 * 伸展由 level 一家说了算、频段只调起伏（GlowMath，AGSL 里是同一组
 * 数），基线薄暗、开口就明显宽一截。颜色是 6A 的整圈流光色环，
 * 相位被声音推着走，亮处跟着挪；控件的三色令牌没破，红还是只给
 * 挂断，炫酷只给光。顶部压一点，状态图标和岛还要读得清。
 *
 * 没样本就塌成灰基线不装聆听；静默缩成一线极淡的流光（连着，在等你），
 * 两者分得开。相位主要被声音推着走，安静时只极慢漂移，不呼吸装活着。
 * 减弱动效时只留静态描边。AGSL 编不过或 API 不够，自动退 Canvas
 * 分层画法并记日志，不让光圈把通话拖垮。
 */
class NailongEdgeGlowView(ctx: Context) : View(ctx), FrameClock.Ticker {

    /** 圈选时降幅不消失：振幅减半，基线不降，通话没断还看得见。 */
    var amplitudeScale = 1f
    // v39 用户纠正：叫奶龙后对话中，用户说话也要响应、随用户语音能量跳；
    // 平时没叫、让闭嘴时不响应。旧 assistantOnly 把麦一路写死清零，
    // 真机只有奶龙说话才亮。改成对话门：通话/拨号意图/长按页在场才
    // 认麦电平，门外麦电平一概不进光（后台光圈本身也只在门内挂窗）。
    private fun dialogueActive(): Boolean =
        FocusNotif.inCallNow || NailongPhase.callIntent || NailongSession.showing

    private val shaderPaint = Paint()
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val bandPath = Path()
    private val rect = RectF()
    private var runtimeShader: android.graphics.RuntimeShader? = null
    private var shaderTried = false
    private var phase = 0f
    private var lastStateKey = ""
    private var cornerPx = 0f

    init {
        isClickable = false; isFocusable = false
        // 同一父容器里压过面板(8)、圈选层(0)、通话坞(24)；触摸它一概不收
        elevation = dp(40).toFloat()
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    override fun onTouchEvent(event: MotionEvent?): Boolean = false
    override fun onAttachedToWindow() { super.onAttachedToWindow(); FrameClock.register(this) }
    override fun onDetachedFromWindow() { FrameClock.unregister(this); super.onDetachedFromWindow() }
    override fun frameView(): View = this

    private fun reducedMotion(): Boolean = try {
        Settings.Global.getFloat(context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
    } catch (e: Exception) { false }

    override fun onFrame(nowMs: Long, dtMs: Long): Boolean {
        val inDialogue = dialogueActive()
        val rec = if (inDialogue && !ShellService.userPaused &&
            !NailongPhase.micMuted && !NailongPhase.holdOn &&
            System.currentTimeMillis() - Recorder.levelAt < 500) Recorder.level else 0f
        val micL = if (inDialogue) AudioLevels.micShown() else 0f
        val tts = if (VoiceSession.speaking) 0.55f else 0f
        val level = max(max(micL, AudioLevels.remoteShown()), max(rec, tts))
        // 相位主要被声音推着走；连着但安静时极慢漂（流光还在），没样本停住
        if (AudioLevels.fresh() || rec > 0.01f) phase += dtMs / 1000f * (0.05f + level * 0.9f) * amplitudeScale
        invalidate()
        if (reducedMotion()) return false
        return AudioLevels.fresh() || level > 0.004f || rec > 0.01f
    }

    /** 装机量地基：窗和光的真 bounds、四个圆角真值，一行日志分清是哪层缩了。 */
    fun logGeometry(why: String) {
        val loc = IntArray(2); getLocationOnScreen(loc)
        val corners = StringBuilder()
        if (Build.VERSION.SDK_INT >= 31) {
            val ins = rootWindowInsets
            for (pos in intArrayOf(RoundedCorner.POSITION_TOP_LEFT, RoundedCorner.POSITION_TOP_RIGHT,
                RoundedCorner.POSITION_BOTTOM_RIGHT, RoundedCorner.POSITION_BOTTOM_LEFT)) {
                corners.append(ins?.getRoundedCorner(pos)?.radius ?: -1).append(',')
            }
        }
        RunLog.i("光圈", "几何 why=" + why + " 光View=" + width + "x" + height +
            " 屏幕位置=(" + loc[0] + "," + loc[1] + ") 圆角真值px=[" + corners +
            "] 用圆角=" + cornerPx.toInt() + "px 光圈=苹果流光" +
            " AGSL=" + (runtimeShader != null) +
            "（验收：高应等于物理屏高、顶边 y=0；红了先查窗 flags，别硬画皮）")
    }

    private fun cornerRadius(): Float {
        if (cornerPx > 0) return cornerPx
        var r = 0
        if (Build.VERSION.SDK_INT >= 31) {
            r = rootWindowInsets?.getRoundedCorner(RoundedCorner.POSITION_TOP_LEFT)?.radius ?: 0
        }
        // 半径故意略大，让系统圆角遮罩把光的边裁干净，不留黑月牙
        cornerPx = if (r > 0) r + dp(4).toFloat() else dp(54).toFloat()
        return cornerPx
    }

    private class Signal(
        val level: Float, val fresh: Boolean, val warmth: Float, val bands: FloatArray
    )

    private fun signal(): Signal {
        val fresh = AudioLevels.fresh() || System.currentTimeMillis() - Recorder.levelAt < 500
        val inDialogue = dialogueActive()
        val rec = if (inDialogue && !ShellService.userPaused &&
            !NailongPhase.micMuted && !NailongPhase.holdOn &&
            System.currentTimeMillis() - Recorder.levelAt < 500) Recorder.level else 0f
        val mic = if (inDialogue) max(AudioLevels.micShown(), rec) else 0f
        val remote = max(AudioLevels.remoteShown(), if (VoiceSession.speaking) 0.55f else 0f)
        val level = (max(mic, remote) * amplitudeScale).coerceIn(0f, 1f)
        // 奶龙说话时暖白芯更亮、你说话时偏奶龙黄：明暗和温度分，不换色相
        val warmth = if (mic + remote <= 0.001f) 0.4f else remote / (mic + remote)
        val bands = FloatArray(8) { i ->
            ((AudioLevels.band(i * 2) + AudioLevels.band(i * 2 + 1)) / 2f * amplitudeScale)
                .coerceIn(0f, 1f)
        }
        return Signal(level, fresh, warmth, bands)
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        if (w <= 0 || h <= 0) return
        val s = signal()
        val key = (if (s.fresh) "fresh" else "nosample") + "/" + reducedMotion()
        if (key != lastStateKey) {
            lastStateKey = key
            RunLog.i("光圈", "光状态 " + key + " level=" + String.format("%.3f", s.level))
        }
        // 只着色边缘条带：外圆角矩形减内缩的圆角矩形，中间整块不算
        val band = dp(52).toFloat()
        val corner = cornerRadius()
        bandPath.reset()
        bandPath.fillType = Path.FillType.EVEN_ODD
        bandPath.addRoundRect(RectF(0f, 0f, w, h), corner, corner, Path.Direction.CW)
        val innerR = max(dp(8).toFloat(), corner - band)
        bandPath.addRoundRect(RectF(band, band, w - band, h - band), innerR, innerR, Path.Direction.CW)
        c.save(); c.clipPath(bandPath)
        if (reducedMotion()) drawStatic(c, w, h, corner, s)
        else if (!drawShader(c, w, h, corner, s)) drawCanvas(c, w, h, corner, s)
        c.restore()
    }

    // ---------- AGSL ----------

    private fun shader(): android.graphics.RuntimeShader? {
        if (shaderTried) return runtimeShader
        shaderTried = true
        if (Build.VERSION.SDK_INT < 33) {
            RunLog.i("光圈", "API " + Build.VERSION.SDK_INT + " 没有 AGSL，用 Canvas 分层画法")
            return null
        }
        runtimeShader = try {
            android.graphics.RuntimeShader(AGSL)
        } catch (e: Exception) {
            RunLog.w("光圈", "AGSL 编译失败，退 Canvas 分层画法：" + e.message)
            null
        }
        if (runtimeShader != null) RunLog.i("光圈", "AGSL 编译成功，边缘条带着色")
        return runtimeShader
    }

    private fun drawShader(c: Canvas, w: Float, h: Float, corner: Float, s: Signal): Boolean {
        val sh = shader() ?: return false
        return try {
            sh.setFloatUniform("uSize", w, h)
            sh.setFloatUniform("corner", corner)
            sh.setFloatUniform("level", s.level)
            sh.setFloatUniform("phase", phase)
            sh.setFloatUniform("warmth", s.warmth)
            sh.setFloatUniform("gray", if (s.fresh) 0f else 1f)
            sh.setFloatUniform("density", resources.displayMetrics.density)
            sh.setFloatUniform("bandsA", s.bands[0], s.bands[1], s.bands[2], s.bands[3])
            sh.setFloatUniform("bandsB", s.bands[4], s.bands[5], s.bands[6], s.bands[7])
            shaderPaint.shader = sh
            c.drawRect(0f, 0f, w, h, shaderPaint)   // 已裁到条带，矩形只是载体
            shaderPaint.shader = null
            true
        } catch (e: Exception) {
            RunLog.w("光圈", "AGSL 绘制失败，本会话退 Canvas：" + e.message)
            runtimeShader = null
            false
        }
    }

    // ---------- Canvas 退路（同信号、同三色，形态降一档精细度） ----------

    private fun drawStatic(c: Canvas, w: Float, h: Float, corner: Float, s: Signal) {
        strokePaint.color = NailongColors.withAlpha(
            if (s.fresh) NailongColors.YELLOW else NailongColors.BASELINE_GRAY, 150)
        strokePaint.strokeWidth = dp(2).toFloat()
        val i = dp(1).toFloat()
        c.drawRoundRect(RectF(i, i, w - i, h - i), corner, corner, strokePaint)
    }

    private fun drawCanvas(c: Canvas, w: Float, h: Float, corner: Float, s: Signal) {
        // 退路同语言：SweepGradient 色环绕中心转，分层描边做出辉光，
        // 伸展和亮度读 GlowMath 同一组数，只是少了频段起伏的细部
        val d = resources.displayMetrics.density
        val bandAvg = s.bands.average().toFloat()
        val spread = GlowMath.extentDp(s.level, bandAvg) * d
        val bright = GlowMath.brightness(s.level, bandAvg)
        val sweep = android.graphics.SweepGradient(w / 2f, h / 2f, GlowPalette.STOPS, null)
        val m = android.graphics.Matrix()
        m.setRotate((phase * 40f) % 360f, w / 2f, h / 2f)
        sweep.setLocalMatrix(m)
        val layers = 9
        for (i in layers - 1 downTo 0) {
            val t = i.toFloat() / (layers - 1)
            val inset = spread * t
            val alpha = ((if (s.fresh) 235f * bright else 60f) *
                (1f - t) * (1f - t) + if (i == 0) 40f else 0f).toInt().coerceIn(0, 240)
            strokePaint.shader = if (s.fresh) sweep else null
            strokePaint.color = NailongColors.withAlpha(
                if (s.fresh) 0xFFFFFFFF.toInt() else NailongColors.BASELINE_GRAY, alpha)
            strokePaint.strokeWidth = (spread / layers * 1.8f).coerceAtLeast(1.2f * d)
            rect.set(inset, inset, w - inset, h - inset)
            val r = max(8f * d, corner - inset)
            c.drawRoundRect(rect, r, r, strokePaint)
        }
        strokePaint.shader = null
    }

    companion object {
        // SDF + 沿边参数 + 真频段。写得保守（不用数组下标），编不过也有 Canvas 退路。
        private const val AGSL = """
uniform vec2 uSize;
uniform float corner;
uniform float level;
uniform float phase;
uniform float warmth;
uniform float gray;
uniform float density;
uniform vec4 bandsA;
uniform vec4 bandsB;

float getBand(float i) {
    i = mod(i, 8.0);
    if (i < 0.5) return bandsA.x;
    if (i < 1.5) return bandsA.y;
    if (i < 2.5) return bandsA.z;
    if (i < 3.5) return bandsA.w;
    if (i < 4.5) return bandsB.x;
    if (i < 5.5) return bandsB.y;
    if (i < 6.5) return bandsB.z;
    return bandsB.w;
}
float bandAt(float u) {
    float x = fract(u) * 8.0;
    float i = floor(x);
    float f = x - i;
    f = f * f * (3.0 - 2.0 * f);
    return mix(getBand(i), getBand(i + 1.0), f);
}
float hash(float n) { return fract(sin(n) * 43758.5453); }

// 6A 色环，和 GlowPalette.STOPS 一组色：蓝 紫 粉 橙 奶龙黄 青蓝
vec3 palette(float t) {
    float x = fract(t) * 6.0;
    float i = floor(x);
    float f = x - i;
    f = f * f * (3.0 - 2.0 * f);
    vec3 c0 = vec3(0.180, 0.420, 1.000);
    vec3 c1 = vec3(0.482, 0.235, 1.000);
    vec3 c2 = vec3(1.000, 0.180, 0.549);
    vec3 c3 = vec3(1.000, 0.478, 0.102);
    vec3 c4 = vec3(1.000, 0.839, 0.039);
    vec3 c5 = vec3(0.098, 0.722, 1.000);
    if (i < 0.5) return mix(c0, c1, f);
    if (i < 1.5) return mix(c1, c2, f);
    if (i < 2.5) return mix(c2, c3, f);
    if (i < 3.5) return mix(c3, c4, f);
    if (i < 4.5) return mix(c4, c5, f);
    return mix(c5, c0, f);
}

half4 main(vec2 p) {
    vec2 c = uSize * 0.5;
    vec2 q = abs(p - c) - c + corner;
    float sd = length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - corner;
    float dist = -sd;
    if (dist < 0.0) return half4(0.0);
    float u = atan((p.y - c.y) / uSize.y, (p.x - c.x) / uSize.x) / 6.28318 + 0.5;
    float band = bandAt(u - phase * 0.015);
    // GlowMath 同一组数：伸展 level 一家说了算，频段只是有界的起伏加项。
    // 安静 3dp 一线，正常说话（level 约 0.5）约 20dp，不用喊
    float extent = density * max(1.5, 3.0 + 34.0 * level + 7.0 * level * (band - 0.35));
    float t = clamp(dist / extent, 0.0, 1.0);
    float glow = pow(1.0 - t, 1.8);
    float core = pow(clamp(1.0 - dist / (3.0 * density), 0.0, 1.0), 1.4);
    float bright = clamp(0.16 + 0.78 * level + 0.14 * level * (band - 0.35), 0.0, 1.0);
    // 亮处沿边挪：一个宽亮斑加一个窄的，相位被声音推着走
    float spot = 0.82
        + 0.38 * pow(0.5 + 0.5 * cos(6.28318 * (u - phase * 0.06)), 3.0)
        + 0.22 * pow(0.5 + 0.5 * cos(6.28318 * (u + phase * 0.041) + 2.1), 5.0);
    float alpha = glow * bright * spot * 0.88 + core * (0.20 + level * 0.66);
    // 颜色在边缘上走；奶龙说话时芯更亮更暖白，你说话时色更饱和
    vec3 col = palette(u - phase * 0.045 + band * 0.02);
    col = mix(col, vec3(1.0, 0.980, 0.940),
        clamp(core * (0.18 + 0.45 * level) + warmth * 0.18 * core, 0.0, 0.72));
    float topDim = mix(0.80, 1.0, clamp(p.y / (90.0 * density), 0.0, 1.0));
    alpha = alpha * topDim;
    col = mix(col, vec3(0.557, 0.557, 0.576), gray);
    alpha = alpha * mix(1.0, 0.40, gray);
    alpha += (hash(p.x * 0.371 + p.y * 0.733) - 0.5) * 0.008;
    alpha = clamp(alpha, 0.0, 0.94);
    return half4(half(col.r * alpha), half(col.g * alpha), half(col.b * alpha), half(alpha));
}
"""
    }
}
