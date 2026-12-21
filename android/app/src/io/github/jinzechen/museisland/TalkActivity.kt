package io.github.jinzechen.museisland

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 整屏通话页（ 第 2 段，旧链退役）。
 *
 * 旧版是个独立的系统 SpeechRecognizer 加 TTS 页面，跟官网通话是两条
 * 链：通话中点进来，它在官网通话旁边又起一套本地听说，还把守护录音
 * 暂停了；助手图没给 LayoutParams，一家吃掉全部高度，控件全被排到
 * 屏幕外面——用户看到的就是黑底一个巨图，什么都干不了。
 *
 * 现在只有两种样子，读的都是真状态：
 * - 通话中（或正在拨）进来：正在通的那通电话整屏版。通话形象、状态、
 *   字幕、通话坞三键，三键和长按页共用 CallControls 一份逻辑，挂断
 *   一样等回执。这里不建识别器、不播本地 TTS、不碰录音。
 * - 没通话进来：不在这里另起一套，直接走长按页同一个入口
 *   （showAssistant），拨号、截图、光圈全是长按页那一套。
 */
class TalkActivity : Activity() {
    private val h = Handler(Looper.getMainLooper())
    private var avatar: IslandAvatarView? = null
    private var statusView: TextView? = null
    private var captionView: TextView? = null
    private var noticeView: TextView? = null
    private var dock: IslandCallDock? = null
    private var inCallSince = 0L
    private var openedSession = false

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private val callUi = object : CallControls.Ui {
        override fun tell(msg: String) { noticeView?.text = msg }
        override fun syncDock() { dock?.syncFromPhase() }
        override fun onEnded() {
            // 回执到了才收。回主页，岛上守着
            h.postDelayed({ if (!isFinishing) finish() }, 650)
        }
        override fun onHangUpFailed() {
            // 亲手挂的出口在长按页的网页态：先叫会话回来，它落长按页，
            // 再让状态机去网页。通话还连着，这里不装没事
            if (openSession()) h.postDelayed({
                Surface.go(SurfaceState.WEB, "通话页挂断没回执，亲手挂")
            }, 600)
        }
    }

    private val tick = object : Runnable {
        override fun run() { refresh(); h.postDelayed(this, 400) }
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        window.statusBarColor = 0xFF000000.toInt()
        window.navigationBarColor = 0xFF000000.toInt()
        if (!IslandState.inCallNow && !IslandPhase.callIntent) {
            // 没通话：走长按页同一入口，这页不另起识别器、不另拨一套
            RunLog.i("唤醒", "通话页打开时没在通话，走长按页同一个入口")
            if (openSession()) { finish(); return }
            // 会话叫不起来就留在这页明说，别闪一下就没了
        }
        buildPage()
        refresh()
    }

    private fun openSession(): Boolean {
        openedSession = true
        if (IslandVoiceInteractionService.showAssistant()) return true
        return try {
            startActivity(Intent(this, AssistTrampolineActivity::class.java))
            true
        } catch (e: Exception) {
            RunLog.w("唤醒", "长按页叫不起来：" + e.message)
            false
        }
    }

    private fun buildPage() {
        val root = FrameLayout(this)
        root.setBackgroundColor(0xFF000000.toInt())
        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        col.gravity = Gravity.CENTER_HORIZONTAL
        col.setPadding(dp(24), dp(72), dp(24), dp(24))   // 顶部让开灵动岛

        val av = IslandAvatarView(this); avatar = av
        av.contentDescription = "Muse"
        col.addView(av, LinearLayout.LayoutParams(dp(220), dp(220)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
        })

        statusView = TextView(this).apply {
            textSize = 20f; setTextColor(IslandColors.TEXT); gravity = Gravity.CENTER
            typeface = android.graphics.Typeface.create("sans-serif-medium",
                android.graphics.Typeface.NORMAL)
            setPadding(0, dp(20), 0, dp(6))
        }
        col.addView(statusView)

        captionView = TextView(this).apply {
            textSize = 17f; setTextColor(IslandColors.TEXT_SEC); gravity = Gravity.CENTER
            setLineSpacing(0f, 1.3f); maxLines = 6
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        col.addView(captionView, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        noticeView = TextView(this).apply {
            textSize = 14f; setTextColor(IslandColors.TEXT_SEC); gravity = Gravity.CENTER
            setLineSpacing(0f, 1.3f)
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        col.addView(noticeView)

        // 回长按页的入口（纯图标，）：打字、圈选、日志都在那边
        val panelBtn = iconOnlyButton(this, "panel", "打开长按页，能打字和圈选", iconDp = 24)
        panelBtn.setOnClickListener {
            RunLog.i("按钮", "你从通话页打开长按页 | 通话=" + IslandState.inCallNow)
            openSession()
        }
        col.addView(panelBtn, LinearLayout.LayoutParams(dp(56), dp(56)).apply {
            gravity = Gravity.CENTER_HORIZONTAL; bottomMargin = dp(14)
        })
        root.addView(col, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT).apply {
            bottomMargin = dp(PanelMetrics.DOCK_BOTTOM_DP + PanelMetrics.DOCK_H_DP + 10)
        })

        val d = IslandCallDock(this, DockActions(
            onHold = { CallControls.toggleHold(this, callUi) },
            onMute = { CallControls.toggleMute(this, callUi) },
            onHangUp = { CallControls.hangUp(this, callUi) },
            onExpand = { openSession() },
            onSwipeUp = { finish() }   // 上滑收起：页关了，通话在岛上继续
        )); dock = d
        root.addView(d, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, dp(PanelMetrics.DOCK_H_DP)).apply {
            gravity = Gravity.BOTTOM
            leftMargin = dp(20); rightMargin = dp(20)
            bottomMargin = dp(PanelMetrics.DOCK_BOTTOM_DP)
        })
        setContentView(root)
    }

    private fun refresh() {
        val snap = IslandPhase.snapshot()
        if (snap.inCall && inCallSince == 0L) inCallSince = System.currentTimeMillis()
        if (!snap.inCall) inCallSince = 0L
        avatar?.setClip(if (snap.inCall || IslandPhase.callIntent) AvatarClip.CALL
            else AvatarClip.IDLE)
        statusView?.text = when {
            snap.inCall && inCallSince > 0 -> {
                val s = (System.currentTimeMillis() - inCallSince) / 1000
                snap.label + " · " + String.format("%d:%02d", s / 60, s % 60)
            }
            IslandPhase.callIntent -> snap.label
            else -> "没在通话"
        }
        captionView?.text = if (snap.inCall) IslandState.lastCaptionText else ""
        dock?.visibility =
            if (snap.inCall || IslandPhase.callIntent) View.VISIBLE else View.INVISIBLE
        dock?.syncFromPhase()
    }

    override fun onResume() {
        super.onResume()
        Surface.machine.reportAppPage(AppPage.TALK, true)
        h.removeCallbacks(tick); h.post(tick)
    }

    override fun onPause() {
        h.removeCallbacks(tick)
        Surface.machine.reportAppPage(AppPage.TALK, false)
        super.onPause()
    }
}
