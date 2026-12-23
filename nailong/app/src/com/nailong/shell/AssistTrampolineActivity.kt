package com.nailong.shell

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log

/**
 * Android 17 透明跳板（2026-12-21 第一段，学 Sovervox 的做法、代码自己写）。
 *
 * 后台直接 showSession 会被系统剥掉截图和控件树，国行机还可能静默过滤
 * SessionService。跳板先以透明 Activity 拿到窗口焦点，再触发会话，
 * 系统就按前台唤醒给数据。ACTION_ASSIST 也注册到这里当兜底入口，
 * 系统或手势从那条路来同样能进会话。
 *
 * 用法克制：平时直连 showSession（已实测能唤醒），上一轮截图被剥了
 * 或助理服务没绑上时才走跳板，不拿没验过的路替换验过的路。
 */
class AssistTrampolineActivity : Activity() {
    private val h = Handler(Looper.getMainLooper())
    private var fired = false
    private var createdAt = 0L

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        if (intent?.getBooleanExtra("wake_fallback", false) == true) {
            // s148可见兜底:长按页两轮没起来,明说+重试+去助理设置(HIG feedback)
            val tv = android.widget.TextView(this)
            tv.text = "长按页没拉起来\n\n系统还没把奶龙认成当前助理。点下面重试，或去系统设置把默认数字助理选回奶龙。"
            tv.textSize = 17f; tv.setTextColor(0xFFFFFFFF.toInt())
            tv.setPadding(64, 160, 64, 64)
            val btn = android.widget.Button(this); btn.text = "重试打开长按页"
            btn.setOnClickListener { WakeRouter.wake(this, "兜底页重试"); finish() }
            val col = android.widget.LinearLayout(this)
            col.orientation = android.widget.LinearLayout.VERTICAL
            col.setBackgroundColor(0xFF101014.toInt()); col.addView(tv); col.addView(btn)
            setContentView(col); return
        }
        createdAt = System.currentTimeMillis()
        Log.i(TAG, "trampoline created action=" + intent?.action)
        // 焦点回调万一不来，600ms 后照样触发，不让用户对着透明页干等
        h.postDelayed({ fire("timeout") }, 600)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) fire("focus")
    }

    private fun fire(why: String) {
        if (fired || isFinishing) return
        fired = true
        TreeDiag.trampolineAt = System.currentTimeMillis()   // 分清抓到自己那几轮跳板在不在场
        val ok = NailongVoiceInteractionService.showNailongDirect()
        Log.i(TAG, "trampoline fire why=" + why + " showSession=" + ok +
            " after " + (System.currentTimeMillis() - createdAt) + "ms")
        if (!ok) {
            // 助理服务没绑上：拉守护服务自愈，用户再长按一次即可
            try {
                startForegroundService(
                    android.content.Intent(this, ShellService::class.java)
                        .setAction(ShellService.ACTION_START))
            } catch (e: Exception) { Log.w(TAG, "guard start", e) }
        }
        // 等会话窗口立住再退场，立刻 finish 有些系统会把会话一起收了。
        // 2026-12-21 十四问没动这个 350ms：报告要求「跳板尽快退场」单独
        // 一版验，别和隐身/笔圈混着下结论。这一版先把三件事记清——跳板
        // 在场多久、系统有没有把自家包名的树送来（AssistCapture 现在会
        // 忽略并记日志）、截图最后是 system 还是 a11y——下一版再动时序。
        h.postDelayed({
            if (!isFinishing) {
                Log.i(TAG, "trampoline leaving after " +
                    (System.currentTimeMillis() - createdAt) + "ms capture=" +
                    AssistCapture.describe())
                finish()
            }
        }, 350)
    }

    companion object { private const val TAG = "NailongTrampoline" }
}
