package io.github.jinzechen.museisland

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.WindowManager

/**
 * 后台能量光圈（上游私人版 v38 同步）：助手在后台和用户对话时，
 * 屏幕周边出现整圈流光，随声音跳动。复用长按页同一 IslandEdgeGlowView
 * （电平来自通话 AudioLevels 远端 + TTS speaking，真声音驱动，不装活）。
 *
 * 响应规矩：叫了/对话中才响应——通话中、拨号意图中、或助手正在
 * 说话（TTS）时才亮；对话中用户说话和助手说话两路都跳（上游 v39
 * 纠正旧 assistantOnly 把麦电平清零、只有助手说话才亮）；平时没叫、
 * 让闭嘴时不响应。
 * 全屏穿透窗：不吃触摸、不抢焦点，前台软件照常操作；长按页开着时
 * 页内已有光圈，这里不重复；横屏隐身（跟岛同一规矩，不挡视频）。
 * 苹果 HIG feedback.md：状态反馈被动呈现、不打断当前任务；
 * gestures.md › Best practices：不与系统手势冲突；
 * accessibility.md：减弱动效时光圈只留静态描边（IslandEdgeGlowView 内）。
 */
class BackgroundGlow(private val svc: AccessibilityService) {
    private val handler = Handler(Looper.getMainLooper())
    private var view: IslandEdgeGlowView? = null
    private var shown = false

    private val tick = object : Runnable {
        override fun run() {
            update()
            handler.postDelayed(this, 350)
        }
    }

    fun start() { handler.removeCallbacks(tick); handler.post(tick) }

    fun stop() {
        handler.removeCallbacks(tick)
        hide()
    }

    private fun want(): Boolean {
        if (IslandGate.lockHidden || LockGate.isKeyguardShowing(svc)) return false // s115锁屏光圈同撤,通话不断
        if (AssistantSession.showing) return false
        if (svc.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) return false
        // 叫了才响应：对话中/拨号意图/助手说话；平时不响应
        return IslandState.inCallNow || IslandPhase.callIntent || VoiceSession.speaking
    }

    private fun update() {
        if (want()) show() else hide()
    }

    private fun show() {
        if (shown) return
        try {
            val wm = svc.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            // 对话门在 EdgeGlowView 里：通话中用户+助手两路都跳，门外不挂窗
            val v = IslandEdgeGlowView(svc)
            val p = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                    WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                PixelFormat.TRANSLUCENT
            )
            p.gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= 30)
                p.layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            wm.addView(v, p)
            view = v; shown = true
            RunLog.i("光圈", "后台能量光圈亮起（对话中，随声音跳）")
        } catch (e: Exception) {
            RunLog.w("光圈", "后台光圈挂不上：" + e.message)
        }
    }

    private fun hide() {
        if (!shown) return
        try {
            val wm = svc.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            view?.let { wm.removeView(it) }
        } catch (ignored: Exception) {}
        view = null; shown = false
    }
}
