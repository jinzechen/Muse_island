package com.nailong.shell

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.Region
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.service.voice.VoiceInteractionSession
import android.util.Log
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 长按电源键的原生助理页（2026-12-21 十四问集成，B 套）。
 *
 * 官网 WebView 藏后台继续通话（INVISIBLE、绝不 onPause），前面是原生
 * 页。结构上分四件，彼此不许挤：[NailongPanel]（奶龙、唯一对话流、能量
 * 条、动作、输入，elevation 8）、[NailongCallDock]（独立通话坞，锚底
 * 78dp，elevation 24，不在面板树里，内容多长都顶不走它）、整屏光圈
 * （elevation 40，不吃触摸）、笔圈层（elevation 0，不许 bringToFront，
 * 残留了也盖不住坞）。键盘只动一个数：同一个 ime/nav 同时喂面板和坞，
 * 网页卡的底部内缩也跟着这个数走，坞永远不压官网输入框。
 *
 * 谁在场只有一个主人：Surface 单状态机（第 2 段），入口全走它一扇门， 
 * 本类只提供每个状态的进出样子。关闭分三种（Allfather MIT 的分工）：明确点挂断才断通话；点外面/系统
 * 藏窗只是收起，通话转岛继续；通话自己结束，页面延迟自关。收起照
 * Buddy：点外面等 350ms 防返回手势误收，先查岛接得住再收。
 *
 * 发送全走 [SendQueue]：落盘才有气泡，官网对话里出现带尾巴的新消息
 * 才翻已送达，未知原样说未知。字幕只有一个主人：页面在场岛只留常态
 * （[IslandGate]），收起岛才接管，笔圈和选文件期间岛整颗隐身。
 */
class NailongSession(ctx: Context) : VoiceInteractionSession(ctx) {
    private val h = Handler(Looper.getMainLooper())
    private var outer: FrameLayout? = null
    private var panel: NailongPanel? = null
    private var dock: NailongCallDock? = null
    private var glow: NailongEdgeGlowView? = null
    private var webBackdrop: WebBackdropView? = null
    private var webEnergy: WaveformView? = null
    private var webEdgeLeft: WebEdgeStripView? = null
    private var webEdgeRight: WebEdgeStripView? = null
    private var webEdgeTop: WebEdgeStripView? = null
    private var webEdgeBottom: WebEdgeStripView? = null
    private var selfShowing = false        // 本实例在不在场（companion 的 showing 分不清新旧实例）
    private var cropReturn = SurfaceState.PANEL   // 圈选退了回哪，状态机进圈选时记
    private var cropExitBySurface = false  // 状态机正在拆圈选，控制器恢复回调别再触发一次转移
    private var baselineCaptionId = ""     // 唤醒时上一通的最后一条，不许它上屏

    private var shownAt = 0L
    private var round = 0
    private var lastLoadingLog = ""
    private var prevInCall = false
    private val avatarClipGate = StableGate<AvatarClip>(600) // s129长按页头像同源同去抖
    private var lastInteractAt = 0L
    private var collapseBlockAt = 0L
    private var analyzingSince = 0L
    private var hideReason = "system"
    private val deliveredSeen = HashSet<String>()
    private val queueShown = HashSet<String>()
    private val queueSig = HashMap<String, String>()
    private var queueRenderDeferred = false
    private var sessionKeyboardUp = false
    private var safeLeftPx = 0; private var safeRightPx = 0; private var safeTopPx = 0
    private var lastInsetsKey = ""
    private var imeWatchListener: ((Int) -> Unit)? = null

    private val autoHide = Runnable {
        // s241:从长按页进网页停留阅读不许自动退出,只能手势/主动退
        if (Surface.current == SurfaceState.WEB) { armAutoHide() }
        else if (!FocusNotif.inCallNow && !NailongPhase.callIntent) {
            Log.i(TAG, "auto hide (idle, no call)"); hideReason = "idle"
            Surface.go(SurfaceState.ISLAND, "十分钟没人碰")
        } else Log.i(TAG, "auto hide skipped, call alive")
    }

    private fun armAutoHide() { h.removeCallbacks(autoHide); h.postDelayed(autoHide, 600000) }

    private val tick = object : Runnable {
        override fun run() {
            refresh()
            h.postDelayed(this, 400)
        }
    }

    private fun dp(v: Int): Int = (v * context.resources.displayMetrics.density).toInt()

    private var lastWebInsetPx = -1

    /**
     * 底两带几何：上沿公式与 WebCapsule.layoutCard 同源
     * （max(岛高,80dp)+4dp），下沿=屏高-网页下内缩。改一处改两处。
     * bottomInsetPx 传 -1 表示沿用上次 insets 的数。
     */
    private fun updateBackdropBand(heightPx: Int, bottomInsetPx: Int) {
        if (bottomInsetPx >= 0) lastWebInsetPx = bottomInsetPx
        val sbId = context.resources.getIdentifier("status_bar_height", "dimen", "android")
        val top = if (sbId > 0) context.resources.getDimensionPixelSize(sbId) else dp(40)
        val bottom = if (heightPx > 0 && lastWebInsetPx >= 0)
            heightPx - lastWebInsetPx else Int.MAX_VALUE
        webBackdrop?.setWebBand(top, bottom)
    }

    /** 本地说明进唯一对话流。mine 的旧调用现在全走队列，这里只剩说明。 */
    private fun addMsg(text: String, mine: Boolean = false) {
        val p = panel ?: return
        if (text.trim().isEmpty()) return
        if (mine) p.chat.addUser(text) else p.chat.addNotice(text)
    }

    /** s112唯一落点:坞/能量/webInset/边缘带/底带/panel/dock全在此一处,
     *  学Kongbai一处算一处落;悬浮窗三路猜高/去抖冻结是形态差异保留在判定层。
     *  s148网页态只留网页本身:坞/能量条恒撤,webInset一条公式
     *  bottomBase=max(ime,真导航栏),键盘起=ime零座位不变,落下只让导航栏。 */
    private fun applyKeyboardLayout(state: KeyboardState, vHeight: Int, inWeb: Boolean) {
        val ime = state.imePx; val kb = state.up; val nav = state.navPx
                panel?.applyInsets(vHeight, ime, nav)
            dock?.applyInsets(ime, nav)
            if (inWeb) dock?.visibility = View.GONE // s148网页下方不留按钮坞
            webEnergy?.visibility = View.GONE // s148网页下方不留虚线能量条
            // 边缘带下沿抬到键盘上沿，贴边键（Q/P）不被带吃；滑退判定不动
            for (strip in listOf(webEdgeLeft, webEdgeRight)) {
                (strip?.layoutParams as? FrameLayout.LayoutParams)?.let {
                    it.bottomMargin = if (kb) ime + dp(76) else dp(240); strip.layoutParams = it // s69 带下沿抬过网页输入行，加号/发送不被带吃
                }
            }
            webEnergy?.layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, dp(PanelMetrics.WEB_ENERGY_H_DP)).apply {
                gravity = android.view.Gravity.BOTTOM
                leftMargin = dp(20); rightMargin = dp(20)
                bottomMargin = PanelMetrics.bottomBase(context, ime, nav) +
                    dp(PanelMetrics.DOCK_BOTTOM_DP + PanelMetrics.DOCK_H_DP + 6)
            }
            // s148学Kongbai:底只让max(导航栏,键盘),不叠加坞/能量座位。
            // 键盘起webInset=ime(输入框骑键盘上沿,零座位不变),
            // 落下只让真导航栏,手势条不占,160dp全归网页。
            // s180:键盘起网页再往上挪,底边停键盘上沿上方16dp,
            // 底部按钮整排露+留空余,不贴键盘边半截。
            // s191:键盘落下也让真实导航栏,网页上挪一截底部整排露
            val webInset = if (kb) PanelMetrics.bottomBase(context, ime, nav) + dp(16)
                else maxOf(PanelMetrics.bottomBase(context, ime, nav), nav)
            WebCapsule.get(context).setWebSafeInsets(state.safeLeftPx, state.safeRightPx)
            WebCapsule.get(context).setWebBottomInset(webInset)
            if (kb) {
                // 底带下半截撤掉：不透明底正是盖键盘的那块
                val sbId = context.resources.getIdentifier("status_bar_height", "dimen", "android")
                val top = if (sbId > 0) context.resources.getDimensionPixelSize(sbId) else dp(40)
                webBackdrop?.setWebBand(top, if (vHeight > 0) vHeight else Int.MAX_VALUE)
            } else updateBackdropBand(vHeight, webInset)
            val ikey = "$ime/$nav/" + vHeight
            if (ikey != lastInsetsKey) {
                lastInsetsKey = ikey
                RunLog.i("布局", "insets 实数 nav=" + nav + "px ime=" + ime + "px 屏高=" +
                    vHeight + " bottomBase=" + PanelMetrics.bottomBase(context, ime, nav) +
                    " 网页态=" + inWeb + " 网页下内缩=" + webInset)
            }
    }

    // ---------- 页面 ----------
    override fun onCreateContentView(): View {
        val ctx = context
        WebCapsule.get(context).start()
        SendQueue.init(ctx)
        try {
            val w = window?.window
            // 这行只是建议值，通话态下系统选流根本不看它（2026-12-21 真机
            // 「按了调小电话」就是这么来的，规矩写在 VolumeKeyPolicy 头上）。
            // s113:建议值只管通话外默认媒体路;通话中onKeyDown真拦截调实际路
            try { w?.setVolumeControlStream(android.media.AudioManager.STREAM_MUSIC) } catch (ignored: Exception) {}
            w?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(0))
            w?.setDimAmount(0f)
            w?.attributes = w.attributes?.apply { windowAnimations = 0 }
            w?.setFlags(
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH)
            @Suppress("DEPRECATION")
            w?.setFlags(0, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
            w?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING or
                WindowManager.LayoutParams.SOFT_INPUT_STATE_UNSPECIFIED)
            // 整屏光圈的地基：边到边、挖孔区也画、系统栏不加对比度遮罩
            try {
                w?.statusBarColor = 0; w?.navigationBarColor = 0
                if (Build.VERSION.SDK_INT >= 29) {
                    w?.isStatusBarContrastEnforced = false
                    w?.isNavigationBarContrastEnforced = false
                }
                if (Build.VERSION.SDK_INT >= 30) {
                    w?.setDecorFitsSystemWindows(false)
                    w?.attributes = w.attributes?.apply {
                        layoutInDisplayCutoutMode =
                            WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                    }
                }
            } catch (e: Exception) { RunLog.w("光圈", "窗口边到边参数没设上：" + e.message) }
        } catch (e: Exception) { Log.w(TAG, "window flags", e) }
        installOutsideTouch()

        val root = FrameLayout(ctx)
        outer = root
        val p = NailongPanel(ctx, PanelActions(
            onCollapse = {
                RunLog.i("按钮", "你点了收起 | 通话=" + WebCapsule.get(context).callStageName())
                collapse("button")
            },
            onWeb = {
                RunLog.i("按钮", "你点了网页 | 健康=" + WebCapsule.get(context).pageHealthReason())
                Surface.go(SurfaceState.WEB, "点了网页")
            },
            onCrop = {
                RunLog.i("按钮", "你点了圈选分析 | 通话=" + FocusNotif.inCallNow)
                Surface.go(SurfaceState.CROP, "圈选按钮")
            },
            onAnalyzeWindow = {
                RunLog.i("按钮", "你点了看当前窗口 | " + AssistCapture.describe())
                analyze(null)
            },
            onExtract = { extractText() },
            onToggleRecording = { toggleRecording() },
            onScreenRecord = {
                RunLog.i("按钮", "你点了录屏 录制中=" + ScreenRecordState.recording)
                if (!ScreenRecordActivity.toggle(ctx))
                    addMsg("录屏没拉起来，你再点一次试试。")
                else if (!ScreenRecordState.recording) collapse("screen-record")
            },
            onLog = {
                RunLog.i("按钮", "你点了日志 | 通话=" + WebCapsule.get(context).callStageName())
                // 单实例第一道闸就在状态机：已经在日志态，连点直接忽略
                Surface.go(SurfaceState.LOG, "点了日志")
            },
            onPlus = {
                // 加号直起系统原生选择器（第 3 段）：不跳网页，选完后台经
                // 已登录页面发送。隐身走状态机 PICKER，通话不断不静音
                RunLog.i("按钮", "你点了加号，我直起原生文件选择器，不进网页 | 通话=" +
                    FocusNotif.inCallNow)
                if (!FilePickerActivity.showNative(ctx))
                    addMsg("系统文件选择器没拉起来，你再点一次加号试试。通话没受影响。")
            },
            onSend = { text -> sendTyped(text) },
            onRetryBanner = {
                RunLog.i("按钮", "你点了立刻再试一次 | 阶段=" + WebCapsule.get(context).callStageName())
                shownAt = System.currentTimeMillis()
                WebCapsule.get(context).retryNow()
            },
            onInteract = { lastInteractAt = System.currentTimeMillis(); armAutoHide() }
        )); panel = p
        val d = NailongCallDock(ctx, DockActions(
            onHold = { toggleHold() },
            onMute = { toggleMute() },
            onHangUp = { hangUp() },
            onRedial = {
                RunLog.i("按钮", "你点了重新通话（挂断留页文字态）")
                panel?.setCallEnded(false); dock?.setTextMode(false)
                WebCapsule.get(context).clickCall(CallSource.MANUAL_REDIAL)
            },
            onExpand = {
                // 坞身点击或上滑回长按页（15:49 那个「只剩坞、没回路」的补法）
                if (Surface.current == SurfaceState.WEB) {
                    RunLog.i("按钮", "你从通话坞回长按页 | 通话=" + FocusNotif.inCallNow)
                    Surface.go(SurfaceState.PANEL, "通话坞展开")
                }
            },
            onSwipeUp = {
                // 收起不抢返回（用户定的）：两边边缘往里都是返回，收起成岛
                // 靠点面板外面，或者从坞上滑这一记
                RunLog.i("按钮", "你从通话坞上滑，收起成岛 | 状态=" + Surface.current +
                    " 通话=" + FocusNotif.inCallNow)
                collapse("swipe-up")
            },
            onInteract = { lastInteractAt = System.currentTimeMillis(); armAutoHide() }
        )); dock = d
        val g = NailongEdgeGlowView(ctx); glow = g
        g.elevation = dp(40).toFloat()   // 光在最上，不吃触摸；圈选层后来加也压不过坞和它
        // 网页态的底和能量条:面板隐身时能量条跟着没了、网页和坞之间
        // 露桌面(2026-12-21 真机图)。底只铺网页区外上下两带,中间透明
        // ——旧版整屏不透明底把网页窗整个盖住(v23 黑屏轮:会话窗
        // mBaseLayer=211000 在网页 overlay 111000 之上),别改回去。
        // 能量条独立一条坐在坞上方,跟面板里那条共用 WaveformView 的
        // 历史和真电平,不是假动画;网页下沿在 insets 里让出它的条带
        val backdrop = WebBackdropView(ctx).apply { visibility = View.INVISIBLE }
        webBackdrop = backdrop
        root.addView(backdrop, FrameLayout.LayoutParams(-1, -1))
        // 网页态原生边缘带:左右各 28dp 透明带,触摸先到会话层,
        // 不等 WebView(旧路被 HyperOS 全面屏手势吃掉,四向滑退不出)。
        // 只在网页态可见并进触摸区,判定复用 EdgeGestures 一张表。
        val stripW = dp(20) // s265 发送键退出判定带 // v45 s57 边缘带收窄到系统全面屏手势宽,不抢正常触摸 // v31:19:53日志左带零DOWN、右带x363-372才成立,40仍被FSG吃,加宽到56
        val onEdgeClaim = {
            if (Surface.current == SurfaceState.WEB)
                Surface.go(SurfaceState.PANEL, "原生边缘带朝里滑")
        }
        val onEdgeTap: (Float, Float) -> Unit = { x, y ->
            if (Surface.current == SurfaceState.WEB) WebCapsule.get(context).tapAt(x, y)
        }
        val onEdgeStream: (Int, Float, Float) -> Unit = { action, x, y ->
            if (Surface.current == SurfaceState.WEB)
                WebCapsule.get(context).tapStream(action, x, y)
        }
        val el = WebEdgeStripView(ctx, EdgeGestures.Swipe.LEFT_IN, onEdgeClaim, onEdgeTap, onEdgeStream)
            .apply { visibility = View.INVISIBLE }
        val er = WebEdgeStripView(ctx, EdgeGestures.Swipe.RIGHT_IN, onEdgeClaim, onEdgeTap, onEdgeStream)
            .apply { visibility = View.INVISIBLE }
        webEdgeLeft = el; webEdgeRight = er
        // v32:左右带只守中段。v31全高56dp把网页图标全吃了——20:07真机
        // 日志:左带连吃汉堡菜单(x15-41,y104-125)、右带吃右上图标
        // (x344-357,y93-114),点按整串被带吞、网页收不到。上下图标区
        // (顶180/底240dp)不进带,点按直达网页;中段贴边滑仍原生快认,
        // 上下区起手的横滑靠网页全屏判定(48dp)兜底。
        root.addView(el, FrameLayout.LayoutParams(stripW, -1).apply {
            gravity = android.view.Gravity.START
            topMargin = dp(180); bottomMargin = dp(240) })
        root.addView(er, FrameLayout.LayoutParams(stripW, -1).apply {
            gravity = android.view.Gravity.END
            topMargin = dp(180); bottomMargin = dp(240) })
        // 上下带(v25 用户:四向都要能退):上带贴网页顶(岛下),下带贴坞上沿,
        // 朝里竖滑回长按页;只吃28dp窄带,内容滚动不受影响,岛布局不动
        val et = WebEdgeStripView(ctx, EdgeGestures.Swipe.TOP_IN, onEdgeClaim)
            .apply { visibility = View.INVISIBLE }
        val eb = WebEdgeStripView(ctx, EdgeGestures.Swipe.BOTTOM_IN, onEdgeClaim)
            .apply { visibility = View.INVISIBLE }
        webEdgeTop = et; webEdgeBottom = eb
        root.addView(et, FrameLayout.LayoutParams(-1, stripW).apply {
            gravity = android.view.Gravity.TOP; topMargin = dp(92)
            leftMargin = stripW; rightMargin = stripW })
        root.addView(eb, FrameLayout.LayoutParams(-1, stripW).apply {
            gravity = android.view.Gravity.BOTTOM; bottomMargin = dp(150)
            leftMargin = stripW; rightMargin = stripW })
        root.addView(p)
        root.addView(d)
        val we = WaveformView(ctx).apply {
            visibility = View.INVISIBLE; elevation = dp(26).toFloat()
        }
        webEnergy = we
        root.addView(we)
        // v31:会话窗左右带设系统手势排除区(分段<=180dp,AOSP上限200),
        // 求HyperOS把边缘起手让给奶龙;不认也不亏,带宽+全屏判定兜底
        try {
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                root.post {
                    val seg = dp(180); val rects = mutableListOf<android.graphics.Rect>()
                    var y0 = 0
                    while (y0 < root.height) {
                        val y1 = minOf(root.height, y0 + seg)
                        rects.add(android.graphics.Rect(0, y0, stripW, y1))
                        rects.add(android.graphics.Rect(root.width - stripW, y0, root.width, y1))
                        y0 = y1
                    }
                    root.systemGestureExclusionRects = rects
                }
            }
        } catch (ignored: Exception) {}
        root.addView(g, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        registerPickerHook()
        Surface.logSink = { RunLog.i("唤醒", "界面状态 " + it) }
        Surface.host = surfaceHost
        // 网页态没有返回/收起文字了，边缘手势和返回键从 WebView 那边报到这里
        WebCapsule.get(context).onWebGesture = { action ->
            h.post {
                if (Surface.current != SurfaceState.WEB) return@post
                when (action) {
                    EdgeGestures.Action.BACK_TO_PANEL ->
                        Surface.go(SurfaceState.PANEL, "网页边缘手势/返回")
                    EdgeGestures.Action.COLLAPSE -> collapse("edge-gesture")
                }
            }
        }
        // s68:预测返回时底下长按页同步露出（0.96→1 缩放+渐显），
        // 跟系统返回底页预览同理；progress=0 且在网页态收回隐身
        WebCapsule.get(context).onPredictiveBack = { prog ->
            h.post {
                if (Surface.current == SurfaceState.WEB) {
                    if (prog > 0f) {
                        panel?.visibility = View.VISIBLE
                        panel?.alpha = 0.4f + 0.6f * prog
                        val sc = 0.96f + 0.04f * prog
                        panel?.scaleX = sc; panel?.scaleY = sc
                    } else {
                        panel?.visibility = View.INVISIBLE
                        panel?.alpha = 1f; panel?.scaleX = 1f; panel?.scaleY = 1f
                    }
                }
            }
        }
        installFocusWatch(root)
        p.applyInsets(0, 0, 0); d.applyInsets(0, 0)
        p.avatar.setClip(AvatarClip.IDLE)
        // v39:键盘高度两路汇总。网页态会话窗让出焦点后 IME insets
        // 可能只报到网页窗，会话这路 ime 会是 0；取两路最大值，
        // 坞/能量条/网页卡照样一起骑到键盘上沿，不双份不缺份。
        var imeFromSession = 0; var imeFromWeb = 0; var imeFromA11y = ImeWatch.heightPx
        var lastNav = 0; var lastHeight = 0
        var keyboardUp = false
        var lastAppliedIme = -1
        var lastAppliedKey = ""
        var kbCandidate: Boolean? = null; var kbCandidateSince = 0L
        var kbSettle: Runnable? = null
        var imeSettle: Runnable? = null
        fun applyAllInsets(height: Int, force: Boolean = false) {
            // v45 s50-s56 病根：三路取大无状态门控，网页键盘高度残留
            // 带回长按页，坞+四工具钮整排被藏只剩空位。网页/窗口表
            // 两路只在网页态认（会话窗让焦点才需要它们）；面板态可
            // 聚焦，只认会话 insets，残留进不来。
            val inWeb = Surface.current == SurfaceState.WEB
            val ime = if (inWeb) maxOf(imeFromSession, imeFromWeb, imeFromA11y)
                else imeFromSession
            val nav = lastNav
            val vHeight = if (height > 0) height else lastHeight
            val kb = ime > dp(80) || (keyboardUp && ImeWatch.anyImeWindow) // s113语音面板变矮不判落下
            // s12租约露出期冻结布局:不跟发送租约抢焦点/重排,收工再落
            if (WebCapsule.get(context).sendLeaseActiveNow()) {
                kbSettle?.let { h.removeCallbacks(it) }
                val r = Runnable { applyAllInsets(lastHeight, force) }
                kbSettle = r; h.postDelayed(r, 700); return
            }
            // s153:布局即时落(输入框不被键盘压500ms再跳),迟滞500ms
            // 只留给键盘态翻转+通话麦让行判定,防候选条抖动误让麦。
            var kbStable = true
            if (kb != keyboardUp) {
                val nowKb = System.currentTimeMillis()
                if (kbCandidate != kb) { kbCandidate = kb; kbCandidateSince = nowKb }
                if (nowKb - kbCandidateSince < 500) {
                    kbStable = false
                    kbSettle?.let { h.removeCallbacks(it) }
                    val r = Runnable { applyAllInsets(lastHeight, force) }
                    kbSettle = r; h.postDelayed(r, 520 - (nowKb - kbCandidateSince))
                } else kbCandidate = null
            } else kbCandidate = null
            // v50 键盘让位:面板态键盘起坞整排 GONE 给键盘,落下恢复。
            // s148网页态坞恒 GONE,只留网页本身,键盘落下也不回来。
            sessionKeyboardUp = if (kbStable) kb else keyboardUp
            if (inWeb) dock?.visibility = View.GONE
            else if (Surface.current == SurfaceState.PANEL)
                dock?.visibility = if (sessionKeyboardUp) View.GONE else View.VISIBLE
            if (kbStable && kb != keyboardUp) {
                keyboardUp = kb
                // s276:键盘落下无通话不恢复通话麦,只释放残留(23:24造麦源头)
                val callLive = WebCapsule.get(context).hasLiveCallForUi() // s277假通话不恢复页面麦
                RunLog.i("键盘", if (kb) "键盘起来 ime=" + ime + "px，坞/能量条/底带让开，通话麦让给输入法"
                    else if (!callLive) "键盘落下，无通话不恢复通话麦，释放残留"
                    else if (inWeb) "键盘落下，网页态只留网页，通话麦恢复"
                    else "键盘落下，坞回来，通话麦恢复")
                if (kb || callLive) WebCapsule.get(context).micYieldForKeyboard(kb)
                else WebCapsule.get(context).releasePageMicIfNoCall("键盘落下无通话")
            } else if (kb && lastAppliedIme > dp(80) &&
                kotlin.math.abs(ime - lastAppliedIme) < dp(56)) {
                // s70 帧证：候选条起落 ime 抖约一候选条高，面板/坞跟着跳。
                // 键盘已起时小抖整组冻结（不去抖后补落），大变（换键盘/
                // 横竖屏）才重排。坞与候选条间留 DOCK_BOTTOM 间隙不压字。
                return
            } else if (kb && !force && ime != lastAppliedIme) {
                // v45 打字干涉/吞字：候选条高度每敲一下就抖，几何
                // 跟着重排会重启 IME 输入连接。键盘已起时小抖去抖
                // 300ms，打字期间几何冻结，停手才落一次。
                imeSettle?.let { h.removeCallbacks(it) }
                val r = Runnable { applyAllInsets(lastHeight, true) }
                imeSettle = r; h.postDelayed(r, 300)
                return
            }
            val appliedKey = "$ime/$nav/$vHeight/$inWeb/$safeLeftPx/$safeRightPx/$safeTopPx"
            if (!force && appliedKey == lastAppliedKey) { // s12 insets同值不重排
                webEnergy?.visibility = View.GONE // s148网页态不留能量条
                if (inWeb) dock?.visibility = View.GONE
                return
            }
            lastAppliedIme = ime; lastAppliedKey = appliedKey
            applyKeyboardLayout(KeyboardState(ime, kb, nav, safeLeftPx, safeRightPx, safeTopPx),
                vHeight, inWeb)
        }
        root.setOnApplyWindowInsetsListener { v, insets ->
            try {
                if (Build.VERSION.SDK_INT >= 30) {
                    imeFromSession = insets.getInsets(
                        android.view.WindowInsets.Type.ime()).bottom
                    lastNav = insets.getInsets(
                        android.view.WindowInsets.Type.navigationBars()).bottom
                    val safe = insets.getInsets(
                        android.view.WindowInsets.Type.systemBars() or
                        android.view.WindowInsets.Type.displayCutout())
                    safeLeftPx = safe.left; safeRightPx = safe.right; safeTopPx = safe.top
                } else @Suppress("DEPRECATION") {
                    lastNav = insets.systemWindowInsetBottom }
            } catch (ignored: Exception) {}
            lastHeight = v.height
            applyAllInsets(v.height)
            insets
        }
        WebCapsule.get(context).onWebImeInset = { ime ->
            if (ime != imeFromWeb) {
                imeFromWeb = ime
                h.post { applyAllInsets(lastHeight) }
            }
        }
        imeWatchListener?.let { ImeWatch.listeners.remove(it) }
        val iw: (Int) -> Unit = { hgt ->
            imeFromA11y = hgt
            h.post { applyAllInsets(lastHeight) }
        }
        imeWatchListener = iw; ImeWatch.listeners.add(iw)
        SendQueue.listener = { bubbles -> renderQueue(bubbles) }
        ScreenRecordState.addListener {
            ScreenRecordState.notice?.let { n ->
                ScreenRecordState.notice = null; addMsg(n)
            }
            panel?.refreshScreenRecordBtn()
        }
        DownloadSync.addListener { msg -> addMsg(msg) }
        renderQueue(SendQueue.bubbles())
        return root
    }

    // ---------- 触摸：面板并上坞，底下 App 还能滚 ----------
    override fun onComputeInsets(outInsets: Insets) {
        super.onComputeInsets(outInsets)
        try {
            outInsets.touchableInsets = Insets.TOUCHABLE_INSETS_REGION
            val region = Region()
            val cropRegion = penCrop.touchableRegion()
            if (Surface.current == SurfaceState.CROP && cropRegion != null) {
                region.set(cropRegion)   // 圈选态只有笔迹，坞不在场也不吃触摸
            } else if (Surface.current == SurfaceState.WEB) {
                // 网页态会话只剩坞和左右边缘带吃触摸，中间整块都归网页
                // s69:键盘起坞隐身但旧写法仍进触摸区，隐形坞正压键盘上沿/网页输入行抢触摸
                dock?.let { if (it.visibility == View.VISIBLE) region.set(it.boundsInParent()) }
                webEdgeLeft?.let { if (it.visibility == View.VISIBLE) region.union(android.graphics.Rect(it.left, it.top, it.right, it.bottom)) }
                webEdgeRight?.let { if (it.visibility == View.VISIBLE) region.union(android.graphics.Rect(it.left, it.top, it.right, it.bottom)) }
                // v32:下带不进触摸区(压底部导航),上滑靠网页判定
            } else if (Surface.current != SurfaceState.PANEL) {
                // 岛/日志/选择器：会话已经让开，触摸区空着
            } else {
                val p = panel
                if (p != null && p.width > 0) {
                    region.set(p.boundsInParent())
                    dock?.let { if (it.visibility == View.VISIBLE) region.union(it.boundsInParent()) }
                } else {
                    val dm = context.resources.displayMetrics
                    region.set(0, (dm.heightPixels * 0.30).toInt(), dm.widthPixels, dm.heightPixels)
                }
            }
            outInsets.touchableRegion.set(region)
            outInsets.contentInsets.set(0, 0, 0, 0)
        } catch (e: Exception) { Log.w(TAG, "computeInsets", e) }
    }

    /** 点面板外面：350ms 后再收，防返回/边缘手势误收（Buddy 的骨架）。 */
    private fun installOutsideTouch() {
        try {
            val w = window?.window ?: return
            val orig = w.callback ?: return
            if (orig is OutsideCallback) return
            w.callback = OutsideCallback(orig) {
                if (!showing || Surface.current != SurfaceState.PANEL) return@OutsideCallback
                val at = System.currentTimeMillis()
                Log.i(TAG, "outside touch, collapse in 350ms unless gesture continues")
                h.postDelayed({
                    if (lastInteractAt <= at && showing) collapse("outside")
                }, 350)
            }
        } catch (e: Exception) { Log.w(TAG, "outside touch", e) }
    }

    private class OutsideCallback(
        private val d: android.view.Window.Callback,
        private val onOutside: () -> Unit
    ) : android.view.Window.Callback by d {
        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
            if (event.actionMasked == MotionEvent.ACTION_OUTSIDE) onOutside()
            return d.dispatchTouchEvent(event)
        }
    }

    // ---------- 收起 / 挂断 / 自终 ----------
    // 认岛窗实物,不认无障碍实例:instance 以前解绑了都不清,这个检查照样说能接
    private fun islandCanCatch(): Boolean = IslandGate.islandAttached()

    private fun collapse(why: String) {
        val now = System.currentTimeMillis()
        if ((FocusNotif.inCallNow || NailongPhase.callIntent) && !islandCanCatch() &&
            now - collapseBlockAt > 3000) {
            collapseBlockAt = now
            // 先自修给 1.5 秒,岛回来直接收;回不来明说缺什么,不说「还没准备好」
            RunLog.w("唤醒", "收起时岛窗不在，我先自检自修 | " + IslandGate.windowState())
            SelfHeal.ensureAll(context, "收起被拦") { health ->
                h.postDelayed({
                    if (islandCanCatch()) collapse(why + "-自修后")
                    else addMsg(when {
                        !health.a11yBound && !health.canWriteSecure ->
                            "无障碍被系统摘了，我也没权限自己写回去，岛暂时回不来。你先别收，通话在这页照常；看门狗模块装上这件事就自动了。"
                        !health.a11yBound -> "无障碍被系统摘了，我正在往回补，你先别收，过几秒再点一次。"
                        else -> "岛窗没挂上，我重挂过还是不行。你先别收，通话在这页照常。"
                    })
                }, 1500)
            }
            return
        }
        hideReason = "collapse-" + why
        RunLog.i("唤醒", "收起，通话转岛继续 | 原因=" + why + " 通话=" + FocusNotif.inCallNow +
            " 意图=" + NailongPhase.callIntent + " 层数=" + (outer?.childCount ?: 0))
        // 状态机先拆当前状态（圈选撤层/网页回屏外）再藏会话。只 hide 不
        // finish，WebView 热着，下次长按是热启动
        Surface.go(SurfaceState.ISLAND, "收起:" + why)
    }

    /** 三键逻辑在 CallControls（整屏通话页共用），这里只说长按页怎么收场。 */
    private val callUi = object : CallControls.Ui {
        override fun tell(msg: String) { addMsg(msg) }
        override fun syncDock() { dock?.syncFromPhase() }
        override fun onEnded() {
            // v50:挂断只断通话,长按页留文字态还能打字;点外面/收起才回岛
            hideReason = "hangup-stay"
            // s241:挂断不把正在看的网页切走,留网页态
            if (Surface.current == SurfaceState.WEB)
                RunLog.i("网页", "挂断了,网页留着不自动退出")
            panel?.setCallEnded(true); dock?.setTextMode(true)
            addMsg("通话已结束，可打字。想再通话点坞上的重新通话，点外面就收起。")
            armAutoHide()
        }
        override fun onHangUpFailed() {
            // 通话还连着：页面不许关，把网页露出来，官网自己的挂断钮就在那层里
            hideReason = "hangup-failed"
            try {
                android.widget.Toast.makeText(context,
                    "没挂断，通话还连着——网页露出来了，点官网的挂断钮",
                    android.widget.Toast.LENGTH_LONG).show()
            } catch (ignored: Exception) {}
            Surface.go(SurfaceState.WEB, "挂断没回执，亲手挂")
        }
    }

    private fun hangUp() {
        if (Surface.current == SurfaceState.CROP)
            Surface.go(cropReturn, "挂断前先退圈选")
        CallControls.hangUp(context, callUi)
    }

    private fun toggleHold() = CallControls.toggleHold(context, callUi)
    private fun toggleMute() = CallControls.toggleMute(context, callUi)

    // ---------- 单状态机的宿主：每个状态进出时界面长什么样，全在这里 ----------

    /**
     * 状态机只管顺序（先关旧、再开新、同状态忽略），这份宿主管每个状态
     * 的样子。每个 enter 都把面板/坞/光的可见性整套摆一遍，不读上一个
     * 状态留下了什么——漏记一个就叠一层，这正是要根除的写法。
     *
     * 对网页只许挪位置、改可见性、改可聚焦性（revealWeb/hideForNative
     * 内部就是这三件事），不 onPause、不重载、不动音频。通话中开任何
     * 界面都不动音频链路，本地 TTS 和识别器的闸在第 1 段那边。
     */
    private val surfaceHost = object : SurfaceMachine.Effects {
        override fun exit(state: SurfaceState, to: SurfaceState, why: String) {
            when (state) {
                SurfaceState.PANEL -> hideKeyboard()
                SurfaceState.WEB -> {
                    hideKeyboard()   // 网页键盘别带回面板/岛上
                    WebCapsule.get(context).hideForNative()
                }
                SurfaceState.CROP -> {
                    // 控制器退出时会回调 restorePageChromeAfterCrop。这次是
                    // 状态机在拆它、目标状态马上自己摆界面，回调别再触发转移
                    cropExitBySurface = true
                    try { penCrop.exit("状态机:" + why) } finally { cropExitBySurface = false }
                    penCrop.sweepOrphans("出圈选自检")
                }
                SurfaceState.LOG -> LogViewerActivity.closeFromSurface(why)
                SurfaceState.PICKER, SurfaceState.ISLAND -> {}
            }
        }

        override fun enter(state: SurfaceState, from: SurfaceState, why: String): Boolean =
            when (state) {
                SurfaceState.ISLAND -> {
                    IslandGate.setTempHidden(false, "回岛上:" + why)
                    if (!IslandGate.islandAttached() && selfShowing) {
                        // 岛不在就别记成功:触发自检、返回 false,状态机自然
                        // 退回长按页,用户不会被晾在虚空里(22:02 就是这么晾的)
                        RunLog.w("唤醒", "回岛失败:岛窗实物不在 | " + IslandGate.windowState())
                        SelfHeal.ensureAll(context, "回岛发现岛不在")
                        false
                    } else {
                        if (selfShowing) hide()
                        true
                    }
                }
                SurfaceState.PANEL -> {
                    if (!selfShowing) false else {
                        setSessionFocusable(true, "回长按页:" + why)
                        WebCapsule.get(context).hideForNative()
                        glow?.amplitudeScale = 1f
                        panel?.visibility = View.VISIBLE
                        dock?.visibility = View.VISIBLE
                        glow?.visibility = View.VISIBLE
                        webBackdrop?.visibility = View.INVISIBLE
                        webEnergy?.visibility = View.INVISIBLE
                        webEdgeLeft?.visibility = View.INVISIBLE
                        webEdgeRight?.visibility = View.INVISIBLE
                        webEdgeTop?.visibility = View.INVISIBLE
                        webEdgeBottom?.visibility = View.INVISIBLE
                        IslandGate.setPagePresent(true, "长按页在场:" + why)
                        IslandGate.setTempHidden(false, "长按页在场:" + why)
                        outer?.requestLayout(); true
                    }
                }
                SurfaceState.WEB -> {
                    if (!selfShowing) false else {
                        // s148岛下整块是网页,只保留网页本身:面板、光、
                        // 坞、能量条全退,回路靠边缘手势/返回键回长按页
                        panel?.visibility = View.INVISIBLE
                        glow?.visibility = View.INVISIBLE
                        dock?.visibility = View.GONE
                        updateBackdropBand(outer?.height ?: 0, -1)
                        webBackdrop?.visibility = View.VISIBLE
                        webEnergy?.visibility = View.GONE
                        webEdgeLeft?.visibility = View.VISIBLE
                        webEdgeRight?.visibility = View.VISIBLE
                        webEdgeTop?.visibility = View.INVISIBLE // v31用户定:下滑不用,上带不吃触摸
                        // v32:下带撤掉。它正压网页底部导航行(20:07日志
                        // BOTTOM_IN连吃x93-300,y669-683的点按,设置/空间
                        // 点不开;加号在带外所以能点)。下→上退出网页判定
                        // 本来就有(底部160dp区上移56dp),不靠这条带。
                        webEdgeBottom?.visibility = View.INVISIBLE
                        IslandGate.setPagePresent(true, "网页态岛留常态:" + why)
                        IslandGate.setTempHidden(false, "网页态:" + why)
                        setSessionFocusable(false, "进网页态:" + why)
                        val wc = WebCapsule.get(context)
                        wc.revealWeb("进网页态:" + why) { r ->
                            if (!r.ok) RunLog.w("网页", "网页态露出没成功(" + r.stage +
                                "),提示层在,边缘手势回长按页")
                        }
                        RunLog.i("网页", "网页态：岛下整块是网页,只留网页本身，通话没动 | 健康=" +
                            wc.pageHealthReason())
                        outer?.requestLayout(); true
                    }
                }
                SurfaceState.CROP -> {
                    if (!selfShowing) false else {
                        cropReturn = if (from == SurfaceState.WEB) SurfaceState.WEB
                            else SurfaceState.PANEL
                        // 隐身清单（面板、坞、岛、光、键盘）在控制器和宿主
                        // 接口里，顺序是先隐身再现截，这里不重复排
                        penCrop.open(why)
                    }
                }
                SurfaceState.LOG -> openLogPage(why)
                SurfaceState.PICKER -> {
                    hideReason = "file-picker"
                    if (selfShowing) hide()   // 选择器已经起成功才走到这，见 FilePickerActivity
                    true
                }
            }
    }

    /**
     * 窗口焦点交接（v39 键盘/复制病根）：会话窗层级在网页悬浮窗之上
     * 且一直可聚焦，IME 目标和选字浮动条都认会话窗，网页输入框点
     * 了键盘不弹、长按复制条挂不上。网页态会话窗改 NOT_FOCUSABLE
     * （触摸不受影响，坞和边缘带照常吃触摸；返回/音量键改走网页窗
     * 自己的 key listener，那边早已接好），焦点真给网页窗；回面板
     * 再把焦点拿回来给原生输入框。
     */
    private fun setSessionFocusable(focusable: Boolean, why: String) {
        try {
            val w = window?.window ?: return
            if (focusable) w.setFlags(0, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
            else w.setFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
            RunLog.i("网页", "会话窗焦点 " + (if (focusable) "拿回" else "让给网页窗") +
                " (" + why + ")")
        } catch (e: Exception) { RunLog.w("网页", "会话窗焦点切换失败:" + e.message) }
    }

    private fun hideKeyboard() {
        try {
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE)
                as android.view.inputmethod.InputMethodManager
            outer?.windowToken?.let { imm.hideSoftInputFromWindow(it, 0) }
        } catch (ignored: Exception) {}
    }

    /**
     * 日志独占一屏。顺序照选文件那条验过的路：页面起成功了会话才让开，
     * 起失败什么都别藏，状态机会退回长按页。日志页关的时候（返回/关闭）
     * 它自己带恢复标志把会话叫回来，不截图、不拨号、不重载。离开是关闭
     * 页面，日志文件一个字节不动。
     */
    private fun openLogPage(why: String): Boolean {
        if (!LogViewerActivity.guard.tryOpen()) {
            RunLog.i("按钮", "日志页已经开着，这次不叠新的 | why=" + why)
        } else {
            try {
                context.startActivity(Intent(context, LogViewerActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
            } catch (e: Exception) {
                LogViewerActivity.guard.closed()
                RunLog.w("按钮", "日志页没拉起来：" + e.message)
                addMsg("日志页没拉起来（" + e.message + "）。日志文件还在，没丢。")
                return false
            }
        }
        hideReason = "log"
        if (selfShowing) hide()   // 助理窗压着 Activity，不让开日志就只能露半截
        return true
    }

    // ---------- 送达队列上屏 ----------
    private fun renderQueue(bubbles: List<SendQueue.Bubble>) {
        val p = panel ?: return
        // v50 打字闪烁:组字(composing)期间不重排队列,停手后补画一次;
        // 状态行照常更新(refresh),对话流不动,候选条不跳。
        val composing = try {
            android.view.inputmethod.BaseInputConnection
                .getComposingSpanStart(p.input.text) >= 0
        } catch (e: Exception) { false }
        if (composing) {
            if (!queueRenderDeferred) {
                queueRenderDeferred = true
                h.postDelayed({
                    queueRenderDeferred = false
                    renderQueue(SendQueue.bubbles())
                }, 700)
            }
            return
        }
        val ids = HashSet<String>()
        // 气泡跨唤醒保留（第 3 段）：未送达的永远在，已送达的留最近 12 条，
        // 不再按唤醒时刻把它们挡在门外（s1 就是这么没的）
        val deliveredKeep = bubbles.filter { it.state == SendQueue.State.DELIVERED }
            .takeLast(12).map { it.id }.toHashSet()
        for (b in bubbles) {
            if (b.state == SendQueue.State.DELIVERED && b.id !in deliveredKeep) continue
            ids.add(b.id); queueShown.add(b.id)
            // v50 气泡签名去抖:id+状态+人话+正文+图+动作没变,整条跳过
            val sig = b.state.name + "|" + b.human + "|" + b.display + "|" +
                (b.imageFile?.absolutePath ?: "") + "/" + (b.imageFile?.length() ?: 0) +
                "/" + b.durationMs + "/" + b.attachBytes +
                "|" + b.canRetry + b.canSkip + b.canDelete + b.canClearAttachment
            if (queueSig[b.id] == sig && p.chat.hasEntry(b.id)) {
                if (b.state == SendQueue.State.DELIVERED && deliveredSeen.add(b.id))
                    NailongPhase.textSentAt = System.currentTimeMillis()
                continue
            }
            queueSig[b.id] = sig
            p.chat.addUser(b.id, b.display)
            if (b.isVideo) p.chat.setQueueVideo(b.id, b.imageFile, b.videoFile,
                b.durationMs, b.attachBytes)
            else if (b.attachMime.isNotEmpty() && !FilePolicy.isImage(b.attachMime))
                p.chat.setQueueFileCard(b.id, b.origName.ifEmpty { b.display },
                    b.attachMime, b.attachBytes)
            else p.chat.setQueueImage(b.id, b.imageFile)   // 截到什么就展示什么
            p.chat.markQueue(b.id, b.human)   // 人话原样，状态挂图上或图下
            val acts = ArrayList<Pair<String, () -> Unit>>()
            if (b.canRetry) acts.add((if (b.state == SendQueue.State.UNKNOWN)
                "重发（先对账）" else "重发") to {
                RunLog.i("按钮", "你点了重发 | act=" + b.id + " 状态=" + b.state)
                SendQueue.retry(b.id) { human -> h.post { addMsg(human) } }
            })
            if (b.canSkip) acts.add("跳过这条" to {
                RunLog.i("按钮", "你点了跳过 | act=" + b.id); SendQueue.skip(b.id)
            })
            if (b.canClearAttachment) acts.add("一键清理输入区附件" to {
                RunLog.i("按钮", "你点了一键清理输入区附件 | act=" + b.id)
                SendQueue.clearComposerAttachments { human -> h.post { addMsg(human) } }
            })
            if (b.canRetry) acts.add("打开网页自己发" to { Surface.go(SurfaceState.WEB, "队列里点打开网页自己发") })
            if (b.canDelete && b.state != SendQueue.State.SENDING) acts.add("删掉" to {
                RunLog.i("按钮", "你删了一条队列 | act=" + b.id + " 状态=" + b.state)
                SendQueue.delete(b.id)
            })
            p.chat.setQueueActions(b.id, acts)
            // 分析态只在真发送时点亮，排队时不假装在分析
            if (b.state == SendQueue.State.SENDING &&
                (b.source == SendQueue.Source.ANALYZE || b.source == SendQueue.Source.CROP)) {
                if (analyzingSince == 0L) analyzingSince = System.currentTimeMillis()
                NailongPhase.analyzingUntil = System.currentTimeMillis() + 20000
            }
            if (b.state == SendQueue.State.DELIVERED && deliveredSeen.add(b.id))
                NailongPhase.textSentAt = System.currentTimeMillis()
        }
        // 删掉/清掉的条目从流里走
        val live = ids
        for (id in queueShown.toList()) if (id !in live) {
            p.chat.removeEntry(id); queueShown.remove(id); queueSig.remove(id)
        }
    }

    private fun sendTyped(text: String) {
        val p = panel ?: return
        val inp = p.input
        lastInteractAt = System.currentTimeMillis()
        val composing = android.view.inputmethod.BaseInputConnection
            .getComposingSpanStart(inp.text) >= 0
        RunLog.i("按钮", "你点了发送，" + text.length + " 个字 | 组字中=" + composing +
            " 通话中=" + FocusNotif.inCallNow + " 框里=" + inp.text.length + "字")
        SendQueue.enqueueTyped(text) { b ->
            if (b == null) {
                addMsg("这句话没存上盘，原文还留在输入框里，没丢。你再点一次发送试试。")
                return@enqueueTyped
            }
            if (inp.text.toString().trim() == text) inp.setText("")
            RunLog.i("送达", "输入框清空后 | act=" + b.id + " 剩下=" + inp.text.length + "字")
        }
    }

    // ---------- 窗口分析 / 文字 ----------
    /**
     * 看当前窗口必须现截（第 3 段）。60 秒放行线删了，唤醒截图再新鲜
     * 也不进发送链——它没隐身过，岛大概率就在图里。隐身清单照干净截法：
     * 整个会话根视图 INVISIBLE（面板、坞、光全在里面）、岛临时隐身、
     * 键盘收掉、等合成器画完，网页在屏外。图和控件树一次捕获绑死，
     * 截到的图以缩略图气泡进对话流，送达状态挂在图上。
     */
    private fun analyze(crop: Rect?) {
        // 两张拼一张(2026-12-21 19:02 用户:截图不全了)。旧路只发隐身
        // 后的干净原屏,岛和面板故意藏了——看底下应用是干净,可用户要
        // 我看他正看到的界面时,我根本看不到自家界面,却像看得到一样。
        // 现在上半是真全屏(岛、面板都在),下半是藏起自家后的原屏,
        // 控件文字仍只认干净那次的同帧对账
        AssistCapture.takeFullShot { full ->
            stealthCapture("看窗口") { cap, err ->
                if (cap == null) addMsg(err ?: "原屏没截下来，我没拿旧画面糊弄你。")
                else if (full != null && crop == null) {
                    val both = try {
                        val out = android.graphics.Bitmap.createBitmap(
                            maxOf(full.width, cap.bitmap.width),
                            full.height + cap.bitmap.height + 8,
                            android.graphics.Bitmap.Config.ARGB_8888)
                        val c = android.graphics.Canvas(out)
                        c.drawColor(android.graphics.Color.YELLOW)
                        c.drawBitmap(full, 0f, 0f, null)
                        c.drawBitmap(cap.bitmap, 0f, (full.height + 8).toFloat(), null)
                        out
                    } catch (e: Exception) { null }
                    enqueueAnalysis(cap, crop, both ?: cap.bitmap,
                        if (both != null) "这张图是两张拼的,中间有一条黄线分开:" +
                            "上半是我眼睛看到的真全屏,奶龙的岛和长按面板都在里面;" +
                            "下半是把奶龙自己的界面藏起来以后截的干净原屏。" +
                            "下面读到的控件文字只对应下半那一屏。\n\n" else "")
                } else enqueueAnalysis(cap, crop)
            }
        }
    }

    private fun stealthCapture(why: String,
                               done: (AssistCapture.Capture?, String?) -> Unit) {
        val root = outer
        hideKeyboard()
        IslandGate.setTempHidden(true, why + "隐身现截")
        root?.visibility = View.INVISIBLE
        var restored = false
        fun restore() {
            if (restored) return; restored = true
            root?.visibility = View.VISIBLE
            IslandGate.setTempHidden(false, why + "现截完成")
            outer?.requestLayout()
        }
        // 两帧 + 180ms，跟圈选一个口径；键盘收起的动画也算在这段时间里
        val go = Runnable {
            AssistCapture.captureFresh(why) { cap, err -> restore(); done(cap, err) }
        }
        if (root != null) root.postOnAnimation { root.postOnAnimation {
            h.postDelayed(go, 180) } }
        else h.postDelayed(go, 180)
        h.postDelayed({ restore() }, 6000)   // 截再慢也不许把人晾在隐身里
    }

    private fun enqueueAnalysis(cap: AssistCapture.Capture, crop: Rect?,
                                bitmap: android.graphics.Bitmap = cap.bitmap,
                                note: String = "",
                                polygon: List<android.graphics.PointF> = emptyList()) {
        RunLog.i("分析", "分析进队列前 | 圈选=" + (crop != null) +
            " 截图年龄=" + (System.currentTimeMillis() - cap.at) + "ms 应用=" + cap.pkg +
            " 控件文字=" + cap.nodes.size + "条" +
            (if (cap.treeDropped.isNotEmpty()) " 树丢了（" + cap.treeDropped + "）" else " 同帧同刻"))
        SendQueue.enqueueAnalysis(bitmap, crop, cap.at,
            note + cap.treeText(crop, polygon = polygon),
            cap.nodes.size, png = polygon.size >= 3) { b ->
            if (b == null) addMsg("分析请求没存上盘，没发出去。你再点一次试试。")
        }
    }

    /**
     * 提取当前屏幕文字（用户 2026-12-21 18:1x 更正定版）。
     *
     * 不是录音转文字，那条整条推翻了：录音存档一段都不碰、不转写任何
     * 录音、不装 sherpa。这里是点了才动、点了才提取当下那一屏——
     * 现在不预提取任何文字，唤醒那份树也不认。走第 3 段现成的隐身
     * 现截链（自有 UI 隐身、TreeDiag 只读当前可见页且排除自家、
     * CapturePolicy 同帧对账），无障碍控件树优先，不做 OCR 猜字。
     * 结果进对话流给用户看，长按或点复制钮能复制，想发给奶龙再点
     * 发送钮。没读到就明说为什么，绝不拿旧树顶替。
     */
    private fun extractText() {
        RunLog.i("分析", "你点了提取当前屏幕文字，我现在隐身读当下这一屏，" +
            "不预提取、不拿旧树、不碰录音 | 通话=" + FocusNotif.inCallNow)
        stealthCapture("提取屏幕文字") { cap, err ->
            if (cap == null) {
                addMsg(err ?: "这一屏没读成，我没拿旧的文字糊弄你。你再点一次试试。")
                return@stealthCapture
            }
            val texts = ScreenTextPolicy.clean(cap.nodes.map {
                ScreenTextPolicy.Line(it.text, it.rect.left, it.rect.top,
                    it.rect.right, it.rect.bottom)
            })
            if (texts.isEmpty()) {
                RunLog.i("分析", "屏幕文字没读到 | 应用=" + cap.pkg +
                    " 节点=" + cap.nodes.size + " 树丢了=" + cap.treeDropped.ifEmpty { "否" })
                panel?.chat?.addNoticeWithAction(
                    (if (cap.treeDropped.isNotEmpty()) cap.treeDropped + "。"
                     else "这一屏的控件树里没读到文字，可能全是图片或自绘界面。") +
                        "图我倒是截到了，你可以让我只看图分析。",
                    "分析当前窗口") { enqueueAnalysis(cap, null) }
                return@stealthCapture
            }
            val snapshot = cap.treeText()
            val n = cap.nodes.size
            RunLog.i("分析", "屏幕文字读到了 | 应用=" + cap.pkg + " 节点=" + n +
                " 整理后=" + texts.size + "条 同帧同刻，树比图晚" + (cap.treeAt - cap.at) + "ms")
            panel?.chat?.addScreenText(
                "这一屏的文字 · " + texts.size + " 条" +
                    (if (cap.pkg.isNotEmpty()) "（" + cap.pkg + "）" else ""),
                ScreenTextPolicy.body(texts)
            ) {
                RunLog.i("按钮", "你点了发给奶龙（提取的屏幕文字） | 节点=" + n)
                SendQueue.enqueueExtract(snapshot, n) { bb ->
                    if (bb == null) addMsg("没存上盘，没发出去。你再点一次试试。")
                }
            }
        }
    }

    // ---------- 笔圈（状态机全在 PenCropController，这里只有宿主接口） ----------
    private val penCrop: PenCropController by lazy {
        PenCropController(context, object : PenCropController.Host {
            override fun cropOuter() = outer
            override fun cropGlow() = glow
            override fun hidePageChromeForCrop() {
                // 圈选态只留原屏和笔迹（用户定的，推翻了「圈到一半能挂断」）：
                // 面板、坞全隐身，岛和光由控制器藏，网页状态机出 WEB 时
                // 已经回屏外了。浮动电平条整段删了，它以前正压在分析钮上
                panel?.visibility = View.INVISIBLE   // 不用 GONE，保 TextureView surface
                dock?.visibility = View.INVISIBLE
                webBackdrop?.visibility = View.INVISIBLE
                webEnergy?.visibility = View.INVISIBLE
                webEdgeLeft?.visibility = View.INVISIBLE
                webEdgeRight?.visibility = View.INVISIBLE
                        webEdgeTop?.visibility = View.INVISIBLE
                        webEdgeBottom?.visibility = View.INVISIBLE
                hideKeyboard()
            }
            override fun restorePageChromeAfterCrop() {
                // 控制器自己退的（确认/取消/返回/两分钟没人碰/现截失败）：
                // 报给状态机，它摆回进圈选前那个状态的整套界面。状态机拆
                // 圈选时 cropExitBySurface 立着，目标状态马上自己摆，这里不插手
                if (cropExitBySurface) return
                if (Surface.current == SurfaceState.CROP)
                    Surface.go(cropReturn, "圈选自己退了")
            }
            override fun cropAnalyze(frame: AssistCapture.Capture, crop: Rect,
                                     polygon: List<android.graphics.PointF>) {
                // s168严格只取圈内:透明底蒙版,不填灰不描边,圈外不算内容
                val bmp = if (polygon.size >= 3) try {
                    val out = android.graphics.Bitmap.createBitmap(
                        crop.width(), crop.height(), android.graphics.Bitmap.Config.ARGB_8888)
                    val cv = android.graphics.Canvas(out)
                    val path = android.graphics.Path()
                    polygon.forEachIndexed { i, pt ->
                        val x = pt.x - crop.left; val y = pt.y - crop.top
                        if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
                    }
                    path.close()
                    cv.save(); cv.clipPath(path)
                    cv.drawBitmap(frame.bitmap, -crop.left.toFloat(), -crop.top.toFloat(), null)
                    cv.restore()
                    out
                } catch (e: Exception) { frame.bitmap } else frame.bitmap
                // 蒙版图已是裁好的,enqueueAnalysis不再按crop二次裁
                enqueueAnalysis(frame, crop, bmp, polygon = polygon)
            }
            override fun cropTell(msg: String) { addMsg(msg) }
        })
    }

    /** 上传隐身的钩子：FilePickerActivity 起成功选择器才回调这里让路。 */
    private fun registerPickerHook() {
        FilePickerActivity.sessionHook = object : FilePickerActivity.SessionHook {
            override fun snapshotForPicker(): FilePickerActivity.Scene? =
                if (!selfShowing) null
                else FilePickerActivity.Scene(Surface.current == SurfaceState.WEB, FocusNotif.inCallNow,
                    System.currentTimeMillis())
            override fun stealthForPicker() {
                Surface.go(SurfaceState.PICKER, "选文件隐身")
            }
        }
    }

    /**
     * 焦点抖一下不许撤圈。旧写法窗口焦点丢 800ms 没回来就无条件撤圈选，
     * 画完的圈和按钮一起没（15:50:16 真机现场），它不查焦点丢给谁了。
     * 冻结帧和笔迹全在本地，通知栏拉下来又推回去，用户应该看到圈还在；
     * 这里现在只记日志，退圈选的门只剩用户动作和状态机。
     */
    /**
     * 通话里音量键在这里真拦截。会话窗不是 Activity，但它有自己的按键回调：
     * VoiceInteractionWindow.onKeyDown 先问会话，会话不要才走 Dialog 和
     * PhoneWindow 的系统兜底（小电话就是兜底选的流）。所以在这儿接住并
     * 返回 true，系统选流没机会运行。聚焦的 View 先跑——输入框和按钮都不吃
     * 音量键，所以键盘开着也到得了这儿；哪天真有 View 吃了，日志里不会有
     * 「音量键加/减」那行，一眼能看出来。通话外 VolumeKeys 直接放行。
     */
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean =
        VolumeKeys.handle(context, event, "长按页") || super.onKeyDown(keyCode, event)

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean =
        VolumeKeys.handle(context, event, "长按页") || super.onKeyUp(keyCode, event)

    private fun installFocusWatch(root: View) {
        root.viewTreeObserver.addOnWindowFocusChangeListener { has ->
            Log.i(TAG, "window focus " + (if (has) "back" else "lost") +
                " surface=" + Surface.current + " crop=" + penCrop.describeState() +
                "（只记日志，不撤任何界面）")
            if (!has && penCrop.isActive)
                RunLog.i("笔圈", "窗口焦点丢了（通知栏？），圈留着不动，焦点回来原样继续")
        }
    }

    private fun toggleRecording() {
        val ctx = context
        // s279录音键只切换被动监听:开着才关,关着点是明确开启
        val pause = KeepAlive.isEnabled(context) && !AppPrefs.userPaused(context)
        RunLog.i("按钮", "你点了" + if (pause) "暂停录音" else "恢复录音")
        val i = Intent(ctx, ShellService::class.java).setAction(
            if (pause) ShellService.ACTION_PAUSE else ShellService.ACTION_RESUME)
        if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        panel?.setRecordingPaused(pause)
        addMsg(if (pause) "录音停了，你点恢复我再开。通话不受影响。" else "录音恢复了。")
    }

    /** s209 任何文件可预览:按类型分发,打不开给目录/元信息+共享出口。 */
    private fun previewWebFile(f: ChatStreamView.WebFile) {
        val pv = panel?.mdPreview ?: return
        pv.showDownload = !f.mine
        pv.onDownload = { WebCapsule.get(context).downloadFile(f.name, f.url, f.text, f.msgId) }
        pv.onShare = { WebCapsule.get(context).shareFile(f.name, f.url, f.text, f.msgId) }
        addMsg("正在打开预览「" + f.name + "」…")
        // s232:正文已随卡上报就直接渲染全文,不fetch占位地址
        if (f.text.isNotBlank() && f.text.trim() !in setOf("{}", "[]", "null")) {
            if (f.isMd || f.text.trimStart().startsWith("#")) pv.show(f.name, f.text)
            else pv.showText(f.name, f.text)
            return
        }
        if (f.mayBeText) {
            // s240:card://无地址正文在预览层,点卡提取;有地址fetch
            val wc2 = WebCapsule.get(context)
            val getText: ((String?) -> Unit) -> Unit =
                if (f.url.startsWith("card://")) { cb -> wc2.extractCardText(f.name, f.msgId, cb) }
                else { cb -> wc2.fetchFileText(f.url, cb) }
            getText { text ->
                val readable = text != null && text.trim() !in setOf("{}", "[]", "null", "undefined") &&
                    text.take(4096).let { h ->
                    h.isNotEmpty() && h.count { it.code < 9 || it.code in 14..31 ||
                        it.code == 0xFFFD } < h.length * 0.02 }
                when {
                    readable && (f.isMd || text!!.trimStart().startsWith("#")) ->
                        pv.show(f.name, text!!)
                    readable -> pv.showText(f.name, text!!)
                    // s278你自己上传的不给下载钮,失败话术也不提下载
                    f.isText -> addMsg("「" + f.name + "」预览没取到内容" +
                        if (f.mine) "，这是你上传的文件，我不回下载链接；点共享钮可用其他软件打开。"
                        else "，点下载钮可直接下载。")
                    else -> previewWebFileBytes(f)
                }
            }
            return
        }
        previewWebFileBytes(f)
    }

    private fun previewWebFileBytes(f: ChatStreamView.WebFile) {
        val pv = panel?.mdPreview ?: return
        WebCapsule.get(context).fetchFileBytes(f.name, f.url) { file ->
            if (file == null) {
                pv.showInfo(f.name, "预览没取到内容（文件太大或网络问题）。\n" +
                    if (f.mine) "这是你上传的文件，我不回下载链接；点共享钮用其他软件打开。"
                    else "点右上下载钮落 Download，或共享钮用其他软件打开。")
                return@fetchFileBytes
            }
            Thread {
                try {
                    when {
                        f.isImage -> {
                            val bmp = android.graphics.BitmapFactory.decodeFile(file.absolutePath)
                            panel?.post {
                                if (bmp != null) pv.showImage(f.name, bmp)
                                else pv.showInfo(f.name, "这张图没解出来，点共享钮用其他软件打开。")
                            }
                        }
                        f.isVideo || f.isAudio -> panel?.post { pv.showVideo(f.name, file) }
                        f.ext == "pdf" -> {
                            val fd = android.os.ParcelFileDescriptor.open(
                                file, android.os.ParcelFileDescriptor.MODE_READ_ONLY)
                            val renderer = android.graphics.pdf.PdfRenderer(fd)
                            val page = renderer.openPage(0)
                            val bmp = android.graphics.Bitmap.createBitmap(
                                720, (720f * page.height / page.width).toInt().coerceIn(200, 1400),
                                android.graphics.Bitmap.Config.ARGB_8888)
                            bmp.eraseColor(android.graphics.Color.WHITE)
                            page.render(bmp, null, null,
                                android.graphics.pdf.PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                            val pages = renderer.pageCount
                            page.close(); renderer.close(); fd.close()
                            panel?.post { pv.showImage(f.name, bmp, "PDF 共 " + pages + " 页，这是第 1 页。") }
                        }
                        f.ext in setOf("zip","docx","xlsx","pptx","apk","jar") -> {
                            val names = ArrayList<String>()
                            java.util.zip.ZipInputStream(file.inputStream()).use { zip ->
                                var e = zip.nextEntry
                                while (e != null && names.size < 60) {
                                    names.add((if (e.isDirectory) "📁 " else "· ") + e.name)
                                    e = zip.nextEntry
                                }
                            }
                            val info = f.ext.uppercase() + " · " + FilePolicy.humanBytes(file.length()) +
                                "\n里面有：\n" + names.joinToString("\n") +
                                "\n\n点共享钮用其他软件打开全文。"
                            panel?.post { pv.showInfo(f.name, info) }
                        }
                        else -> {
                            val head = file.inputStream().use { it.readBytes().take(4096).toByteArray() }
                            val printable = head.count { it in 9..13 || it in 32..126 } >
                                head.size * 0.85
                            val info = if (printable && head.isNotEmpty())
                                String(head, Charsets.UTF_8)
                            else f.ext.uppercase() + " 文件 · " + FilePolicy.humanBytes(file.length()) +
                                "\n这个类型长按页里打不开全文，点共享钮用其他软件打开，或下载钮落 Download。"
                            panel?.post { pv.showInfo(f.name, info) }
                        }
                    }
                } catch (e: Exception) {
                    panel?.post { pv.showInfo(f.name,
                        "预览出了岔子：" + e.javaClass.simpleName + "\n点共享钮用其他软件打开。") }
                }
            }.apply { isDaemon = true; start() }
        }
    }

    // ---------- 刷新 ----------
    private fun refresh() {
        // v45 s59/s60:坞恢复不靠单次回调——每轮巡检强制复位,
        // 进页/键盘落下/网页返回漏了哪次,400ms内自愈
        if (Surface.current == SurfaceState.PANEL && !sessionKeyboardUp &&
            dock?.visibility != View.VISIBLE)
            dock?.visibility = View.VISIBLE
        if (Surface.current == SurfaceState.PANEL && sessionKeyboardUp &&
            dock?.visibility == View.VISIBLE)
            dock?.visibility = View.GONE
        // s148网页态巡检自愈:坞/能量条漏摆出来400ms内撤下,只留网页
        if (Surface.current == SurfaceState.WEB) {
            if (dock?.visibility == View.VISIBLE) dock?.visibility = View.GONE
            if (webEnergy?.visibility == View.VISIBLE) webEnergy?.visibility = View.GONE
        }
        val snap = NailongPhase.snapshot()
        panel?.update(snap)
        dock?.syncFromPhase()
        val capId = FocusNotif.lastCaptionId
        if (capId.isNotEmpty() && capId != baselineCaptionId) {
            panel?.chat?.upsertCaption(capId, FocusNotif.lastCaptionText)
        }
        // s225:文件卡脱离字幕baseline闸门全量对账,唤醒清屏后也能重上
        run {
            for ((fid, fjson) in synchronized(FocusNotif.captionFilesById) {
                    LinkedHashMap(FocusNotif.captionFilesById) })
                panel?.chat?.setCaptionFiles(fid, fjson,
                    { f -> WebCapsule.get(context).downloadFile(f.name, f.url, f.text, f.msgId) },
                    { f -> previewWebFile(f) },
                    { f -> WebCapsule.get(context).shareFile(f.name, f.url, f.text, f.msgId) },
                    { f, cb ->
                        val src = f.thumb.ifEmpty { f.url }
                        WebCapsule.get(context).fetchFileBytes(f.name, src, 4_194_304) { file ->
                            if (file == null) cb(null)
                            else Thread {
                                val bmp = try {
                                    if (f.isVideo && f.thumb.isEmpty()) {
                                        val r = android.media.MediaMetadataRetriever()
                                        r.setDataSource(file.absolutePath)
                                        val b = r.getFrameAtTime(500_000)
                                        r.release(); b
                                    } else android.graphics.BitmapFactory.decodeFile(file.absolutePath)
                                } catch (e: Exception) { null }
                                panel?.chat?.post { cb(bmp) }
                            }.apply { isDaemon = true; start() }
                        }
                    },
                    { f, cb ->
                        val wc3 = WebCapsule.get(context)
                        // s240:摘录同路;网页可见时不主动点卡打扰阅读
                        if (f.url.startsWith("card://")) {
                            if (wc3.webRevealed()) cb(null)
                            else wc3.extractCardText(f.name, f.msgId) { t -> cb(t) }
                        } else wc3.fetchFileText(f.url) { t -> cb(t) }
                    })
        }
        // 状态过期了形象也回常态：页面冻住时头像 sha 跟状态词一起冻，
        // 只修文字不修形象，岛和面板还是会挂着一副旧活儿的样子
        val statusFresh = OfficialStatusPolicy.isFresh(FocusNotif.officialText,
            FocusNotif.officialAt, System.currentTimeMillis(), snap.inCall)
        // 大图跟岛共用同一个判定:旧版没接交叉校验,岛修对了面板还能站着发呆
        val avSample = FocusNotif.pageAvatar
        val avDecision = ClipResolve.resolve(avSample,
            AvatarAssets.clipBySha(avSample?.sha)?.name,
            AvatarAssets.clipOf(snap.statusText)?.name,
            statusFresh, snap.inCall, null, System.currentTimeMillis())
        val wantAvatarClip = if (snap.inCall) AvatarClip.CALL
            else try { AvatarClip.valueOf(avDecision.clip) }
                catch (e: Exception) { AvatarClip.IDLE }
        val shownAvatarClip = avatarClipGate.offer(wantAvatarClip, System.currentTimeMillis())
        panel?.avatar?.setClip(shownAvatarClip,
            if (shownAvatarClip == wantAvatarClip && !snap.inCall && avDecision.phaseMs >= 0)
                avDecision.phaseMs else 0)
        if (analyzingSince > 0 && FocusNotif.captionAt > analyzingSince) {
            NailongPhase.analyzingUntil = 0; analyzingSince = 0
        }
        val now = System.currentTimeMillis()
        // s277 有效通话要真连接证据，假 inCallNow 不把已结束翻回通话态
        val effectiveInCall = snap.inCall &&
            WebCapsule.get(context).hasLiveCallForUi()
        if (effectiveInCall) { panel?.setCallEnded(false); dock?.setTextMode(false) }
        if (prevInCall && !effectiveInCall && showing && hideReason != "hangup-stay") {
            // v50:通话自己结束也不自关,留文字态还能打字;点外面才收
            RunLog.i("通话", "通话自己结束了，页面留文字态不自关")
            panel?.setCallEnded(true); dock?.setTextMode(true)
            addMsg("通话已结束，可打字。想再通话点坞上的重新通话，点外面就收起。")
            armAutoHide()
        }
        prevInCall = effectiveInCall
        updateBanner()
    }

    private fun updateBanner() {
        val p = panel ?: return
        val wc = WebCapsule.get(context)
        // 先看失败：失败时页面可能看着健康，旧逻辑「健康就藏横幅」会把失败吞掉
        val failure = wc.callFailureText()
        if (failure.isNotEmpty()) {
            p.setBanner(failure, showRetry = true, showWeb = true)
            if (lastLoadingLog != "failed") {
                lastLoadingLog = "failed"
                RunLog.w("通话", "失败横幅上屏，两个出口都给了（再试一次/打开网页）")
            }
            return
        }
        if (FocusNotif.inCallNow) { p.setBanner(null); return }
        val stage = wc.callStageText()
        if (stage.isNotEmpty()) {
            // 还在拨：状态机知道第几轮等了多久，页面不再按 reason 猜文案
            p.setBanner(stage, showRetry = wc.callWaitedSecs() >= 20, showWeb = false)
            return
        }
        if (wc.pageHealthy()) { p.setBanner(null); return }
        val reason = wc.pageHealthReason()
        val tries = wc.pageReloadAttempts()
        p.setBanner(when {
            reason.startsWith("http") || reason == "error-page" ->
                "官网刚回了个错误页，我已经拦下来自动刷新了" +
                    (if (tries > 0) "（第 " + tries + " 次）" else "") + "。"
            reason.startsWith("net") -> "网络断了一下，我在自动重连。"
            else -> "页面在加载，不用你点任何东西。"
        }, showRetry = true, showWeb = true)
        val key = reason + "/" + tries
        if (key != lastLoadingLog) {
            lastLoadingLog = key
            RunLog.i("网页", "加载横幅 | 原因=" + reason + " 重载=" + tries + "次")
        }
    }

    // ---------- 屏幕上下文时序 ----------
    /** 先藏自己和岛、等合成器画干净原屏，再无障碍截。旧字幕烧不进图。 */
    private fun captureClean(done: (Boolean) -> Unit) {
        val root = outer
        val t0 = System.currentTimeMillis()
        IslandGate.setTempHidden(true, "分析截图前藏岛")
        root?.visibility = View.INVISIBLE
        fun restore() {
            root?.visibility = View.VISIBLE
            IslandGate.setTempHidden(false, "分析截图完成")
        }
        h.postDelayed({
            AssistCapture.a11yScreenshot { ok ->
                restore()
                RunLog.i("分析", "补截" + (if (ok) "成功" else "失败") + " | 耗时=" +
                    (System.currentTimeMillis() - t0) + "ms " + AssistCapture.describe())
                done(ok)
            }
        }, 180)
        h.postDelayed({ if (outer?.visibility == View.INVISIBLE) restore() }, 2000)
    }

    override fun onHandleScreenshot(screenshot: Bitmap?) {
        super.onHandleScreenshot(screenshot)
        AssistCapture.onSystemScreenshot(screenshot)
    }

    override fun onHandleAssist(state: AssistState) {
        super.onHandleAssist(state)
        AssistCapture.onStructure(context, state.assistStructure,
            state.index, state.count, state.isFocused)
    }

    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        // v50 锁屏闸：系统/跳板/恢复标志都绕不过这一道。锁着不进会话、
        // 不截图、不拨通话；正在进行的通话不强挂，解锁后长按恢复。
        if (LockGate.blocked(context, "onShow")) {
            hideReason = "locked"; showing = false; selfShowing = false
            try { hide() } catch (ignored: Exception) {}
            return
        }
        showing = true; selfShowing = true; lastShownAt = System.currentTimeMillis()
        // 选文件回来的恢复放最前面：跳过截图、跳过拨号、不重置现场、不重抽光
        if (args?.getString(FilePickerActivity.KEY_RESTORE) ==
                FilePickerActivity.RESTORE_FILE_PICKER) {
            restoreFromPicker(args); return
        }
        if (args?.getString(FilePickerActivity.KEY_RESTORE) ==
                LogViewerActivity.RESTORE_LOG) {
            restoreFromLog(); return
        }
        FilePickerActivity.onSessionShownNormally()
        penCrop.sweepOrphans("onShow自检")
        // 长按永远落长按页：状态机先关掉还占着场的那个（日志页关掉、
        // 网页回屏外、圈选撤层），reenter 因为系统藏窗可能没走完 onHide。
        // 放在入场动画和截图之前，面板先真在场再谈样子
        Surface.go(SurfaceState.PANEL, "长按唤醒", reenter = true)
        panel?.setCallEnded(false); dock?.setTextMode(false)
        // s279打开长按页录音钮形态跟持久真状态走,不假装在录、不自动开
        panel?.setRecordingPaused(!(KeepAlive.isEnabled(context) && !AppPrefs.userPaused(context)))
        IslandGate.setPagePresent(true, "长按页唤醒")
        IslandGate.setTempHidden(false, "长按页唤醒")
        shownAt = System.currentTimeMillis()
        lastLoadingLog = ""; hideReason = "system"; collapseBlockAt = 0
        // 真唤醒才抽光线档位；通话还活着时对话不清，上一通的最后一条不许回潮
        GlowTier.rollForWake()
        if (!FocusNotif.inCallNow) {
            // 只清上一通的字幕和说明。队列气泡跨唤醒保留，本通话内更不清
            panel?.chat?.clearExceptQueue()
            panel?.energyBar?.clearHistory()
            baselineCaptionId = FocusNotif.lastCaptionId
            renderQueue(SendQueue.bubbles())
        }
        panel?.markCrashUnread(RunLog.lastCrashText.isNotEmpty())
        panel?.playEntrance()
        panel?.post { glow?.logGeometry("唤醒") }
        round = AssistCapture.beginRound(context)
        val myRound = round
        val wc = WebCapsule.get(context)
        RunLog.i("唤醒", "长按页起来了 | flags=" + showFlags + " 健康=" + wc.pageHealthReason() +
            " 通话=" + wc.callStageName() + " 截图开关=" + AssistCapture.shotEnabled +
            " 层数=" + (outer?.childCount ?: 0) + " " + SendQueue.describe())
        panel?.post {
            RunLog.i("唤醒", "页面可见了 | 唤醒到可见=" + (System.currentTimeMillis() - shownAt) + "ms")
        }
        if (!AssistCapture.shotEnabled) {
            h.postDelayed({ if (showing && round == myRound) captureClean { } }, 120)
        } else {
            h.postDelayed({
                if (showing && round == myRound && AssistCapture.screenshot == null) {
                    AssistCapture.screenshotStripped = true
                    RunLog.w("唤醒", "系统 240ms 没给截图，我用无障碍兜底（下次唤醒试跳板）")
                    captureClean { }
                }
            }, 240)
        }
        // 不管本地以为在不在通话,先点亮拿新鲜心跳再说(第 6 问)。
        // 旧流程看见僵尸 inCall 就不拨号不点亮,队列堵到他亲手开网页
        SelfHeal.ensureAll(context, "长按唤醒")
        wc.wakeAndVerify("长按唤醒")
        if (wc.zombieNotice.isNotEmpty()) {
            addMsg(wc.zombieNotice); wc.zombieNotice = ""
        }
        // s264 长按只开页:拨号只认亲手/开关。陈旧inCallNow不许设意图绕开关重拨
        val autoCallOn = AppPrefs.autoCall(context)
        val intentBefore = NailongPhase.callIntent
        val wakeDecision = WakeCallPolicy.decide(
            FocusNotif.inCallNow, intentBefore, autoCallOn)
        RunLog.i("唤醒", "拨号判定=" + wakeDecision + " 自动通话开关=" +
            (if (autoCallOn) "开" else "关") + " 本地通话=" + FocusNotif.inCallNow +
            " 意图(唤醒前)=" + intentBefore)
        when (wakeDecision) {
            WakeCallPolicy.Decision.RESUME ->
                RunLog.i("唤醒", "回页面，通话意图还在,心跳正在核;核出是僵尸我会自动重拨")
            WakeCallPolicy.Decision.AUTO_DIAL -> {
                RunLog.i("唤醒", "激活自动通话开着,长按自动拨号")
                wc.clickCall(CallSource.AUTO_SWITCH)
            }
            WakeCallPolicy.Decision.TEXT_STALE -> {
                // s277 本地说在通话却没人给过意图：显示已结束进文字态，
                // 禁恢复页面麦；心跳两轮空证据判死上闩清假状态。
                // 真连接证据随后出现时 tick 会翻回通话态，不误杀。
                NailongPhase.callIntent = false
                panel?.setCallEnded(true); dock?.setTextMode(true)
                wc.releasePageMicIfNoCall("TEXT_STALE假通话禁恢复麦")
                RunLog.i("唤醒", "本地说在通话但没显式意图,显示已结束不恢复麦,心跳核实中")
            }
            WakeCallPolicy.Decision.TEXT -> {
                // s118默认不自动通话:文字态,手动点坞上通话钮才拨;发送不被拨号闸挡
                NailongPhase.callIntent = false
                panel?.setCallEnded(true); dock?.setTextMode(true)
                RunLog.i("唤醒", "激活自动通话关着,进长按页文字态,手动点通话才拨")
                SendQueue.kick("text-mode-wake")
            }
        }
        FocusNotif.callPriority = true
        FocusNotif.callPriorityAt = System.currentTimeMillis()
        prevInCall = FocusNotif.inCallNow
        h.removeCallbacks(tick); h.post(tick); armAutoHide()
    }

    /** 选文件回来的现场恢复。文件在隐身时已经交回网页了，这里只把样子摆回去。 */
    private fun restoreFromPicker(args: Bundle) {
        val wantWeb = args.getBoolean(FilePickerActivity.KEY_WEB_MODE, true)
        val files = args.getInt(FilePickerActivity.KEY_FILES, 0)
        shownAt = System.currentTimeMillis()
        hideReason = "system"; collapseBlockAt = 0
        penCrop.sweepOrphans("选文件恢复自检")
        IslandGate.setPagePresent(true, "选文件回来")
        IslandGate.setTempHidden(false, "选文件回来")
        Surface.go(if (wantWeb) SurfaceState.WEB else SurfaceState.PANEL,
            "选文件回来", reenter = true)
        FocusNotif.callPriority = true
        FocusNotif.callPriorityAt = System.currentTimeMillis()
        prevInCall = FocusNotif.inCallNow
        h.removeCallbacks(tick); h.post(tick); armAutoHide()
        panel?.post { glow?.logGeometry("恢复") }
        FilePickerActivity.pendingNotice?.let { addMsg(it); FilePickerActivity.pendingNotice = null }
        RunLog.i("上传", "现场恢复完成 文件" + files + "个 网页模式=" + wantWeb +
            " 通话=" + FocusNotif.inCallNow + "（没截图、没拨号、WebView没重载、光没重抽）")
    }

    /**
     * 日志页关了回长按页。跟选文件恢复同一口径：不截图、不拨号、不重载、
     * 不清对话——用户只是去翻了眼日志，通话和现场都该原样。通话在日志
     * 期间自己结束了也照样落长按页，不偷偷重拨。
     */
    private fun restoreFromLog() {
        shownAt = System.currentTimeMillis()
        hideReason = "system"; collapseBlockAt = 0
        penCrop.sweepOrphans("日志回来自检")
        panel?.markCrashUnread(RunLog.lastCrashText.isNotEmpty())
        Surface.go(SurfaceState.PANEL, "日志页关了回来", reenter = true)
        FocusNotif.callPriority = true
        FocusNotif.callPriorityAt = System.currentTimeMillis()
        prevInCall = FocusNotif.inCallNow
        h.removeCallbacks(tick); h.post(tick); armAutoHide()
        RunLog.i("唤醒", "日志看完回长按页 通话=" + FocusNotif.inCallNow +
            "（没截图、没拨号、日志文件没动）")
    }

    override fun onBackPressed() {
        if (Surface.current == SurfaceState.CROP && penCrop.onBackPressed()) return
        RunLog.i("按钮", "你按了返回 | 界面状态=" + Surface.current)
        if (Surface.current == SurfaceState.WEB)
            Surface.go(SurfaceState.PANEL, "返回键回长按页")
        else collapse("back")
    }

    override fun onHide() {
        setSessionFocusable(true, "会话藏窗")
        showing = false; selfShowing = false
        // 系统自己藏的（不是状态机让我藏的）：面板/网页/圈选都落岛上，
        // 状态机拆干净当前状态。日志和选择器本来就是我让开的，状态留着，
        // 它们关的时候会带恢复标志把我叫回来
        if (Surface.current == SurfaceState.PANEL || Surface.current == SurfaceState.WEB ||
                Surface.current == SurfaceState.CROP)
            Surface.go(SurfaceState.ISLAND, "会话被系统藏了:" + hideReason)
        // 日志态岛只留常态：日志独占一屏，字幕不许展开盖住它，
        // 通话中点岛照样能回长按页。其余时候岛接管
        IslandGate.setPagePresent(Surface.current == SurfaceState.LOG,
            "会话藏窗:" + hideReason)
        try { WebCapsule.get(context).returnToOverlay() } catch (ignored: Exception) {}
        h.removeCallbacks(tick); h.removeCallbacks(autoHide)
        FrameClock.logFrameStats()
        RunLog.i("唤醒", "页面藏了 | 原因=" + hideReason + " 通话=" + FocusNotif.inCallNow +
            " 意图=" + NailongPhase.callIntent + " 界面状态=" + Surface.current +
            " 层数=" + (outer?.childCount ?: 0) + " " + AssistCapture.describe())
        if (!FocusNotif.inCallNow && !NailongPhase.callIntent) {
            // s276:面板隐藏无通话停页面全部音轨并复位模式,不占声道
            try { WebCapsule.get(context).releasePageMicIfNoCall("面板隐藏无通话") }
            catch (ignored: Exception) {}
            try {
                val ctx = context
                val i = Intent(ctx, ShellService::class.java).setAction(ShellService.ACTION_START)
                if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
            } catch (e: Exception) { Log.w(TAG, "resume guard", e) }
        }
        super.onHide()
    }

    companion object {
        private const val TAG = "NailongSession"
        @Volatile var showing = false
        @Volatile var lastShownAt = 0L // s148 WakeRouter onShow 回执
    }
}
