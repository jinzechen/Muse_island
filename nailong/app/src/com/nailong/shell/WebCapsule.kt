package com.nailong.shell

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.PermissionRequest
import org.json.JSONObject
import org.json.JSONTokener

/**
 * 内置网页壳真同步（2026-12-20 用户新思路）：不扫外部窗口，
 * 奶龙 APP 内嵌 WebView 常驻实时运行 muse.ai 官网胶囊，
 * JS 注入读胶囊状态文字+头像元素位置，岛显示真实文字；
 * 头像帧直接截 WebView 渲染（官网动画本体，非本地循环图）。
 * 用户在 WebCapsuleActivity 里登录一次，CookieManager 持久化共享。
 * 不代输密码、不读 cookie 值、不外传页面内容，状态文字只上岛。
 * 界面本身纯 Kotlin 原生，网页壳只跑官网胶囊同步，不做 UI。
 */
class WebCapsule private constructor(c: Context) {
    private val ctx: Context = c.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private var web: WebView? = null
    // s153:容器当窗根,WebView 是子视图。键盘内缩只改子视图 bottomMargin,
    // 窗口几何恒定——学 Kongbai root padding 落点。旧版 WebView 本人是窗根,
    // layoutCard 改窗高把 IME 顶掉,键盘约1.1秒起落循环+拼音被吞(日志实数)。
    private var webRoot: android.widget.FrameLayout? = null
    private var started = false
    @Volatile private var lastText = ""
    @Volatile private var lastUrl = ""
    @Volatile private var pageReady = false
    @Volatile private var loggedIn = false
    @Volatile private var lastLogAt = 0L
    @Volatile private var avL = 0
    @Volatile private var avT = 0
    @Volatile private var avR = 0
    @Volatile private var avB = 0
    @Volatile private var hasAvatar = false
    @Volatile private var captureReloaded = false
    private val netSeen = HashSet<String>()
    @Volatile private var pollInFlight = false
    @Volatile private var pollInFlightSince = 0L
    @Volatile private var emptyProbeStage = 0
    @Volatile private var lastStatsLog = ""
    @Volatile private var lastRtcLost = 0L
    @Volatile private var lastRtcConc = 0L
    @Volatile private var lastRtcLogAt = 0L
    @Volatile private var lastAudLog = ""
    @Volatile private var idleSince = 0L
    @Volatile private var lastReloadAt = 0L
    // 岛旧状态的账（探针四条修法）：当前值第一次出现、空状态从哪轮起、
    // 这句忙碌词清过节点缓存没有、重载过没有。一句旧话不许反复触发
    @Volatile private var statusSince = 0L
    @Volatile private var statusEmptySince = 0L
    @Volatile private var busyRescannedAt = 0L
    @Volatile private var busyReloadedAt = 0L

    /** 网页态边缘手势/返回键报到会话。方向映射在 EdgeGestures 一张表里。 */
    @Volatile var onWebGesture: ((EdgeGestures.Action) -> Unit)? = null
    /** s68 预测返回进度 0..1 报会话：底下长按页同步露出（缩放/透明）。 */
    @Volatile var onPredictiveBack: ((Float) -> Unit)? = null
    private var predDir = 0 // 1=左缘朝右 -1=右缘朝左 0=底部朝上

    private fun reducedMotion(): Boolean = try {
        android.provider.Settings.Global.getFloat(ctx.contentResolver,
            android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
    } catch (ignored: Exception) { false }

    /** 跟手段：网页卡跟手指位移+缩放+圆角+阴影，progress 报会话露底页。 */
    fun predictiveProgress(dir: Int, inwardDp: Float) {
        val wv = web ?: return; if (!borrowed) return
        predDir = dir
        val d = ctx.resources.displayMetrics.density
        val widthDp = (if (cardW > 0) cardW else ctx.resources.displayMetrics.widthPixels) / d
        val prog = PredictiveBack.progress(inwardDp, widthDp)
        wv.animate().cancel()
        if (dir == 0) { wv.translationY = -(inwardDp * 0.55f).coerceAtMost(110f) * d; wv.translationX = 0f }
        else { wv.translationX = PredictiveBack.txDp(dir, inwardDp) * d; wv.translationY = 0f }
        val sc = PredictiveBack.scale(prog); wv.scaleX = sc; wv.scaleY = sc
        wv.elevation = PredictiveBack.elevationDp(prog) * d
        val r = PredictiveBack.radiusDp(prog) * d
        wv.outlineProvider = object : android.view.ViewOutlineProvider() {
            override fun getOutline(v: android.view.View, o: android.graphics.Outline) {
                o.setRoundRect(0, 0, v.width, v.height, r)
            }
        }
        wv.clipToOutline = prog > 0f
        onPredictiveBack?.invoke(prog)
    }

    /** 取消：233ms 回弹原位（AOSP cancel），底页同步收回。 */
    fun predictiveCancel() {
        val wv = web ?: return
        onPredictiveBack?.invoke(0f)
        if (reducedMotion()) { predictiveReset(); return }
        wv.animate().translationX(0f).translationY(0f).scaleX(1f).scaleY(1f)
            .setDuration(PredictiveBack.CANCEL_MS)
            .setInterpolator(android.view.animation.DecelerateInterpolator())
            .withEndAction { predictiveReset() }.start()
    }

    /** 提交：180ms 滑出收尾再真回长按页，不瞬间消失。 */
    fun predictiveCommit(why: String) {
        val wv = web ?: run { onWebGesture?.invoke(EdgeGestures.Action.BACK_TO_PANEL); return }
        RunLog.i("按钮", "预测返回提交 " + why + " dir=" + predDir)
        if (reducedMotion()) {
            predictiveReset(); onPredictiveBack?.invoke(0f)
            onWebGesture?.invoke(EdgeGestures.Action.BACK_TO_PANEL); return
        }
        val d = ctx.resources.displayMetrics.density
        val tx = if (predDir == 0) 0f else predDir * 150f * d
        val ty = if (predDir == 0) -150f * d else 0f
        wv.animate().translationX(tx).translationY(ty).scaleX(0.92f).scaleY(0.92f)
            .alpha(0.85f).setDuration(PredictiveBack.COMMIT_MS)
            .setInterpolator(android.view.animation.AccelerateInterpolator())
            .withEndAction {
                onPredictiveBack?.invoke(0f)
                onWebGesture?.invoke(EdgeGestures.Action.BACK_TO_PANEL)
                predictiveReset()
            }.start()
    }

    fun predictiveReset() {
        val wv = web ?: return
        wv.animate().cancel()
        wv.translationX = 0f; wv.translationY = 0f
        wv.scaleX = 1f; wv.scaleY = 1f; wv.alpha = 1f; wv.elevation = 0f
        wv.clipToOutline = false
    }
    /** 网页窗自己的 IME 内缩报到会话（会话窗让出焦点后 insets 可能只到网页窗）。 */
    @Volatile var onWebImeInset: ((Int) -> Unit)? = null
    // v39 键盘/复制：页面真状态（只记布尔，不记内容）。编辑框聚焦时
    // 原生补 showSoftInput；选字/编辑中横滑判定让行，不抢选字拖拽。
    @Volatile private var editableFocused = false
    @Volatile private var selectionActive = false

    // 页面健康状态(08:46实证:03:49装机时官网回502,死页面躺5小时没人刷新,
    // 长按直接把灰错误页摊给用户)。不健康=不上屏+退避重载,恢复自动续通话。
    @Volatile private var healthy = false
    @Volatile private var healthReason = "loading"
    @Volatile private var loadingSince = 0L
    @Volatile private var emptySince = 0L
    @Volatile private var reloadAttempts = 0
    @Volatile private var reloadPending = false
    @Volatile private var lastHealthyAt = 0L
    @Volatile private var pendingCall = false
    @Volatile private var dialing = false
    @Volatile private var cardWanted = false
    fun pageHealthy(): Boolean = healthy
    /** 日志里网址只留 host+path，查询串可能带东西，一律截掉。 */
    private fun safeUrl(u: String?): String = try {
        val x = java.net.URI(u ?: ""); (x.host ?: "?") + (x.path ?: "")
    } catch (e: Exception) { "?" }
    fun pageHealthReason(): String = healthReason
    fun pageReloadAttempts(): Int = reloadAttempts
    fun callPending(): Boolean = pendingCall

    fun isLoggedIn(): Boolean = loggedIn
    fun lastText(): String = lastText
    fun lastUrl(): String = lastUrl

    /** 常驻隐藏 WebView：挂屏外透明不可触窗口保证渲染，内容区按手机宽布局。 */
    fun start() {
        main.post {
            if (started) return@post
            started = true
            try {
                val wv = WebView(ctx)
                wv.setBackgroundColor(0xFF101014.toInt()) // 防长按白屏
                try { wv.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false) } catch (ignored: Exception) {}
                web = wv
                configure(wv)
                // 划后台/杀进程后守护拉回:通话意图落盘过且10分钟内,自动重拨接上
                try {
                    val sp = ctx.getSharedPreferences("call_intent_persist", 0)
                    if (AppPrefs.autoCall(ctx) && sp.getBoolean("want", false) && // s118关自动通话不擅自重拨
                        
                        System.currentTimeMillis() - sp.getLong("at", 0) < 600_000) {
                        RunLog.i("通话", "进程被杀后拉回,通话意图还在,自动重拨")
                        main.postDelayed({ if (!FocusNotif.inCallNow) clickCall(CallSource.PROCESS_RESTORE) }, 3000)
                    }
                } catch (ignored: Exception) {}
                // 送达队列接上这个 WebView（十四问集成）：旧 sendToOfficial 已删，
                // 发送只认官网对话里带尾巴的新消息 id。重建 WebView 时重新 attach，
                // transport 每次现读 web，不会指着死掉的旧实例。
                SendQueue.init(ctx)
                SendQueue.attach(object : SendQueue.Transport {
                    override fun pageState() = SendQueue.Page(
                        hasWeb = web != null && pageReady,
                        health = healthReason,
                        inCall = FocusNotif.inCallNow,
                        dialing = callActive() && !FocusNotif.inCallNow)   // 拨号中途不注入
                    override fun wakePage(why: String, cb: (String) -> Unit) =
                        wakeForSend(why, cb) // s114发送租约露出硬等证据
                    override fun pageWorkDone(why: String) { restoreSendLease(why = why); shortenWake(why) }
                    override fun eval(js: String, cb: (String?) -> Unit) {
                        main.post {
                            val w = web
                            if (w == null) { cb(null); return@post }
                            w.evaluateJavascript(js) { v ->
                                cb(try {
                                    if (v == null || v == "null") null
                                    else JSONTokener(v).nextValue()?.toString()
                                } catch (e: Exception) { v })
                            }
                        }
                    }
                })
                // 网页卡露脸时焦点在这个悬浮窗上，音量键在这里接。旧写法无条件
                // 吃键调媒体，通话外也劫持、keeper 兜底时还调错路；现在跟长按页
                // 和 Activity 共用 VolumeKeys：只在通话里接，调实际出声那路。
                // 网页收在屏外时这扇窗 NOT_FOCUSABLE，键根本到不了这儿——
                // 那时候焦点在会话窗，归 NailongSession.onKeyDown 管。
                wv.setOnKeyListener { _, keyCode, ev ->
                    if (VolumeKeys.handle(ctx, ev, "网页")) {
                        true
                    } else if (keyCode == android.view.KeyEvent.KEYCODE_BACK && borrowed) {
                        // 网页悬浮窗拿着焦点，返回键到不了会话。文字出口删了，
                        // 返回和边缘手势是回长按页的两条路
                        if (ev.action == android.view.KeyEvent.ACTION_UP) {
                            RunLog.i("按钮", "你按了返回（网页态），回长按页")
                            onWebGesture?.invoke(EdgeGestures.Action.BACK_TO_PANEL)
                        }
                        true
                    } else false
                }
                installEdgeGestures(wv)
                // 网页窗自己的 IME insets：会话窗在网页态让出焦点后，
                // 键盘高度可能只报到这扇窗。转交会话统一算下内缩，
                // 键盘起来网页卡和坞一起骑到键盘上沿（HIG virtual-
                // keyboards:键盘是界面的一部分，别盖住正在编辑的框）。
                wv.setOnApplyWindowInsetsListener { _, insets ->
                    try {
                        if (android.os.Build.VERSION.SDK_INT >= 30) {
                            val ime = insets.getInsets(
                                android.view.WindowInsets.Type.ime()).bottom
                            onWebImeInset?.invoke(ime) // v45:回屏外也要报0,残留高度不许带回面板
                        }
                    } catch (ignored: Exception) {}
                    insets
                }
                wv.addJavascriptInterface(PageBridge(), "NailongBridge")
                wv.addJavascriptInterface(FetchBridge(), "MuseFetch")
                WebDownload.install(ctx, wv, "NailongBridge")
                wv.addJavascriptInterface(AnimInventory.Bridge(ctx), "NailongAnim")
                wv.webChromeClient = object : WebChromeClient() {
                    override fun onShowFileChooser(view: WebView?,
                            cb: android.webkit.ValueCallback<Array<android.net.Uri>>?,
                            params: WebChromeClient.FileChooserParams?): Boolean {
                        // 送达注入期间点到附件钮拉起的选文件器不是用户要的，按住
                        if (SendQueue.fileChooserSuppressed()) {
                            cb?.onReceiveValue(null); return true
                        }
                        return if (cb != null) FilePickerActivity.show(ctx, cb, params) else false
                    }
                    override fun onConsoleMessage(m: android.webkit.ConsoleMessage): Boolean {
                        val msg = m.message() ?: ""
                        if (m.messageLevel() == android.webkit.ConsoleMessage.MessageLevel.ERROR ||
                            msg.contains("voice", true) || msg.contains("call", true) ||
                            msg.contains("rtc", true) || msg.contains("microphone", true)) {
                            Log.w(TAG, "console " + m.messageLevel() + " " + msg.take(220))
                            if (netSeen.add("console " + msg.take(90)))
                                RunLog.w("网页", "官网页面自己报错：" + msg.take(220))
                        }
                        return true
                    }
                    override fun onPermissionRequest(request: PermissionRequest) {
                        // 官网通话要麦克风：APP 已有录音权限时直接授予网页
                        try {
                            val host = request.origin?.host ?: ""
                            if (!(host == "muse.ai" || host.endsWith(".muse.ai"))) {
                                request.deny(); RunLog.w("网页","非官网origin要媒体权限,拒了 host="+host); return
                            }
                            val want = request.resources.filter {
                                it == PermissionRequest.RESOURCE_AUDIO_CAPTURE ||
                                it == PermissionRequest.RESOURCE_VIDEO_CAPTURE
                            }.toTypedArray()
                            if (want.isNotEmpty()) request.grant(want) else request.deny()
                            Log.i(TAG, "web permission grant=" + want.joinToString())
                        } catch (e: Exception) { Log.w(TAG, "web permission", e) }
                    }
                }
                wv.webViewClient = object : WebViewClient() {
                    override fun onPageStarted(v: WebView, url: String,
                            fav: android.graphics.Bitmap?) {
                        try { v.evaluateJavascript(DARK_JS, null) } catch (ignored: Exception) {}
                        loadingSince = System.currentTimeMillis(); emptySince = 0L; emptyProbeStage = 0
                        lastNameAt = 0L; lastCallBtnAt = 0L   // 旧页面的可拨证据不许带到新页面
                        if (healthy) { healthy = false; healthReason = "loading" }
                    }
                    override fun onReceivedHttpError(v: WebView,
                            req: android.webkit.WebResourceRequest,
                            resp: android.webkit.WebResourceResponse) {
                        // 主框架5xx/429(官网502 ROUTER_*就是这个):记死页,退避重载,不等用户
                        if (req.isForMainFrame && (resp.statusCode >= 500 || resp.statusCode == 429)) {
                            markDead("http" + resp.statusCode, true)
                        }
                    }
                    override fun onReceivedError(v: WebView,
                            req: android.webkit.WebResourceRequest,
                            err: android.webkit.WebResourceError) {
                        if (req.isForMainFrame)
                            markDead("net" + err.errorCode + ":" + err.description, true)
                    }
                    override fun onRenderProcessGone(v: WebView, d: android.webkit.RenderProcessGoneDetail): Boolean {
                        // 渲染进程死了不让 App 陪葬，销毁重建（Cookie 还在）
                        Log.w(TAG, "render process gone crash=" + d.didCrash() + ", rebuild")
                        RunLog.w("崩溃", "网页的渲染进程死了（" + (if (d.didCrash()) "崩溃" else "被系统回收") +
                            "），奶龙本体没事，我重建网页壳" +
                            (if (FocusNotif.inCallNow) "。这通电话会被掐断，这是系统层面的，我不装作还连着" else ""))
                        if (web === v) rebuildWebView("render-gone")
                        return true
                    }
                    override fun onPageFinished(v: WebView, url: String) {
                        pageReady = true; lastUrl = url
                        Log.i(TAG, "page finished url=" + safeUrl(url) + " health=" + healthReason)
                        try { v.evaluateJavascript(DARK_JS, null) } catch (ignored: Exception) {}
                        try { v.evaluateJavascript(SELECTION_JS, null) } catch (ignored: Exception) {}
                        try { v.evaluateJavascript(MD_RENDER_JS, null) } catch (ignored: Exception) {}
                        try { v.evaluateJavascript(JS_INSTALL, null) } catch (ignored: Exception) {} // 尽早装通话声道钩子
                        CookieManager.getInstance().flush()
                        if (!captureReloaded && !healthReason.startsWith("http") &&
                            !healthReason.startsWith("net")) {
                            captureReloaded = true
                            // hook 已随轮询注入，重载一次抓首屏接口/推送通道
                            main.postDelayed({
                                if (!FocusNotif.inCallNow && !callActive())
                                    try { v.reload() } catch (ignored: Exception) {}
                            }, 1200)
                        }
                    }
                }
                val d = ctx.resources.displayMetrics.density
                val w = (412 * d).toInt()
                val h = (800 * d).toInt()
                wv.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
                wv.layout(0, 0, w, h)
                val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                val p = WindowManager.LayoutParams(
                        w, h, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                        PixelFormat.TRANSLUCENT)
                p.gravity = Gravity.TOP or Gravity.START
                // 2026-12-21 用户视频实证:没加 LAYOUT_NO_LIMITS 时系统把屏外窗口钳回
                // 全屏(frame=[0,152][1280,2707], canOcclude=true),NOT_TOUCHABLE 让触摸
                // 能穿过去,但 Google 密码管理这类敏感页会拒绝被遮挡的触摸,整页点不动。
                p.x = -w - 4; p.y = 0; p.alpha = 0.01f // 全屏外,连2px边都不留,免得敏感页判部分遮挡
                val root = android.widget.FrameLayout(ctx)
                root.addView(wv, android.widget.FrameLayout.LayoutParams(
                    android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                    android.widget.FrameLayout.LayoutParams.MATCH_PARENT))
                webRoot = root
                try {
                    wm.addView(root, p)
                    Log.i(TAG, "resident webview attached offscreen")
                } catch (e: Exception) {
                    Log.w(TAG, "overlay attach failed, draw-only mode", e)
                }
                // 首载必须点亮着:冷启动也一样,hidden 下官网只给骨架。
                // 没人给租约就自己领 60 秒,渲完轮询到点退回 INVISIBLE
                if (System.currentTimeMillis() >= effectiveWakeUntil())
                    grantWake("首载", 60_000)
                wv.visibility = View.VISIBLE   // 窗在全屏外,只是点亮渲染
                try { wv.onResume(); wv.resumeTimers() } catch (ignored: Exception) {}
                wv.loadUrl(HOME)
                main.removeCallbacks(poll)   // 重建时旧轮询链先撤，不然每重建一次多一条常驻轮询
                main.postDelayed(poll, 2500)
                Log.i(TAG, "web capsule start loading " + HOME)
            } catch (e: Exception) {
                Log.e(TAG, "start failed", e)
                started = false
            }
        }
    }

    /**
     * 音频模式只归这一处管（0.5.0 第 1 段）。旧版两头不一致：轮询在接通 4 秒后
     * 切一次 MODE_NORMAL 就再也不管，enforceSpeakerChannel 每 5 秒看见通话态却
     * 故意不切模式。Chromium 重协商或再开麦把模式顶回 IN_COMMUNICATION 之后，
     * 声音还从扬声器出、音量键却归通话声道管——16:11 的「小电话」就是这么来的。
     *
     * 现在：建立期（接通后 4 秒内）只钉扬声器路由、不碰模式，通话建立中改模式
     * 断过 WebRTC 有 03:16 日志实证；稳定后发现被顶回就再切，有冷却、切多了
     * 冷却拉长，不跟 Chromium 每轮轮询打架。只切 IN_COMMUNICATION，MODE_IN_CALL
     * 是真电话的，网页通话不去抢它。每次变化进 RunLog，旧版只进 logcat，
     * 探针想核对时刻时已经滚没了。
     */
    @Volatile private var inCallSince = 0L
    private var lastRouteAt = 0L
    private var modeFlipCount = 0
    private var lastModeFlipAt = 0L
    private var lastModeSeen = -1

    private fun modeName(m: Int): String = when (m) {
        android.media.AudioManager.MODE_NORMAL -> "媒体"
        android.media.AudioManager.MODE_IN_COMMUNICATION -> "通话通信"
        android.media.AudioManager.MODE_IN_CALL -> "真电话"
        android.media.AudioManager.MODE_RINGTONE -> "铃声"
        else -> "模式" + m
    }

    private var lastReleaseAt = 0L
    /**
     * 音量声道一处管（v39，真机 dumpsys audio 实证 2026-12-22 21:10）：
     * mAudioModeOwner mMode=3(MODE_IN_COMMUNICATION) mPid=奶龙进程；
     * 奶龙两路 AAudio started usage=USAGE_VOICE_COMMUNICATION；
     * Active communication device=speaker；日志每约 5 秒
     * setSpeakerphoneOn(true) from 奶龙 pid 反复重申（21:07:53/59、
     * 21:08:04/10/16）。病根就是旧 maintainAudioMode 通话分支每 5 秒
     * setSpeakerphoneOn(true)+setCommunicationDevice(speaker)，把通信
     * 态钉死——v38 只放行音量键没用，系统按通信态强制走通话路，
     * 抖音里按音量调的还是通话音量。
     *
     * 用户目标：不通话时抖音音量键调媒体/扬声器；奶龙通话时也不占
     * 通话声道（下行本来就是通话前预建的 MEDIA AudioContext）。
     * 改法：周期重申整段删掉。只做释放：模式被 Chromium 开麦顶成
     * IN_COMMUNICATION 就切回 MODE_NORMAL + clearCommunicationDevice
     * + speakerphone 关，通话内外同一规矩、只在模式不对时动手并记
     * 日志。不碰任何一路音量值，不改系统设置。真电话（MODE_IN_CALL
     * / telecom isInCall）绝不碰。
     */
    private fun releaseAudioChannel(why: String) {
        val now = System.currentTimeMillis()
        if (now - lastReleaseAt < 200) return // v51音量全局污染:快放
        try {
            val tm = ctx.getSystemService(Context.TELECOM_SERVICE) as? android.telecom.TelecomManager
            if (tm?.isInCall == true) return
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
            if (am.mode == android.media.AudioManager.MODE_IN_CALL) return
            val commDev = if (android.os.Build.VERSION.SDK_INT >= 31)
                am.communicationDevice else null
            if (am.mode == android.media.AudioManager.MODE_NORMAL && commDev == null) return
            lastReleaseAt = now
            if (android.os.Build.VERSION.SDK_INT >= 31) {
                try { am.clearCommunicationDevice() } catch (ignored: Exception) {}
            }
            @Suppress("DEPRECATION") try { am.isSpeakerphoneOn = false } catch (ignored: Exception) {}
            am.mode = android.media.AudioManager.MODE_NORMAL
            RunLog.i("通话", "放开通信声道(" + why + ") mode→媒体，音量键归系统媒体/扬声器路" +
                " 通话=" + FocusNotif.inCallNow + " 意图=" + NailongPhase.callIntent)
        } catch (e: Exception) { Log.w(TAG, "release audio", e) }
    }

    private var audioWatchdog: Runnable? = null
    private var audioWatchdogUntil = 0L
    @Volatile private var idleCommModeSince = 0L
    /**
     * s276 音频模式看门狗（轮询每轮调）：无通话/无拨号意图时模式还
     * 残留 MODE_IN_COMMUNICATION 超过 5 秒，且别家没在录音（别家
     * VoIP 在录绝不碰），判定自家残留：停页面轨+复位 MODE_NORMAL。
     * 真电话 MODE_IN_CALL / telecom 通话中 releaseAudioChannel 内有闸。
     */
    fun checkIdleAudioMode() {
        try {
            if (FocusNotif.inCallNow || callActive() || NailongPhase.callIntent) {
                idleCommModeSince = 0L; return
            }
            val am = ctx.getSystemService(Context.AUDIO_SERVICE)
                as android.media.AudioManager
            if (am.mode != android.media.AudioManager.MODE_IN_COMMUNICATION) {
                idleCommModeSince = 0L; return
            }
            val otherRec = am.activeRecordingConfigurations.any {
                try {
                    it.javaClass.getMethod("getClientUid").invoke(it) as Int !=
                        android.os.Process.myUid()
                } catch (e: Exception) { false }
            }
            if (otherRec) { idleCommModeSince = 0L; return }
            val now = System.currentTimeMillis()
            if (idleCommModeSince == 0L) { idleCommModeSince = now; return }
            if (now - idleCommModeSince >= 5_000) {
                idleCommModeSince = 0L
                RunLog.w("通话", "音频模式看门狗：无通话残留通信模式超5秒，释放页面麦并复位")
                releasePageMicIfNoCall("模式看门狗")
            }
        } catch (e: Exception) { Log.w(TAG, "idle audio mode", e) }
    }

    /** s113所有权:只有本进程真在通话/拨号/刚挂断收尾期才掰模式;
     *  闲置时别的VoIP(微信/QQ)通信态绝不碰。watchdog到期自停,不常驻。
     *  s276 补闲置残留看门狗（checkIdleAudioMode，别家在录不碰）。 */
    private fun maintainAudioMode() {
        checkIdleAudioMode()
        val active = FocusNotif.inCallNow || callActive() || NailongPhase.callIntent
        VolumeKeys.callActive = active; if (active) VolumeKeys.ensureAudible(ctx)
        if (active) audioWatchdogUntil = System.currentTimeMillis() + 15_000
        if (audioWatchdog == null && System.currentTimeMillis() < audioWatchdogUntil) {
            val r = object : Runnable { override fun run() {
                val act = FocusNotif.inCallNow || callActive() || NailongPhase.callIntent
                VolumeKeys.callActive = act; if (act) VolumeKeys.ensureAudible(ctx)
                if (act) { audioWatchdogUntil = System.currentTimeMillis() + 15_000
                    releaseAudioChannel("watchdog250ms-本进程通话") }
                else if (System.currentTimeMillis() < audioWatchdogUntil)
                    releaseAudioChannel("watchdog收尾复查")
                if (System.currentTimeMillis() < audioWatchdogUntil) main.postDelayed(this, 250)
                else { audioWatchdog = null; VolumeKeys.callActive = false
                    RunLog.i("通话", "音量watchdog停了(通话结束+收尾期满,不常驻不误伤别家VoIP)") }
            } }
            audioWatchdog = r; main.postDelayed(r, 250)
        }
        if (active) releaseAudioChannel("通话中保媒体路")
    }

    /** 页面死了(5xx/网络错/错误页文本/长空):先撤下屏(用户永远看不到灰错误页),
     *  再按退避自动重载。通话中不撤不重载,免得掐断WebRTC。 */
    private fun markDead(reason: String, schedule: Boolean) {
        main.post {
            if (FocusNotif.inCallNow) {
                Log.i(TAG, "page dead ignored in call: " + reason); return@post
            }
            if (callActive()) {
                // 洞二的修法：通话意图存续期间健康检查不许判死、不许排重载。
                // 拨号后页面读不到胶囊太常见了（切到连接中界面、重载空白期），
                // 恢复权全归通话状态机——它有超时、阶梯和总预算，不会无限等。
                // 这里只记证据：哪一刻、什么原因、当时在第几轮。
                if (healthReason != reason) {
                    healthReason = reason
                    RunLog.w("网页", "页面看着不健康（" + reason + "），但通话在" +
                        stageHuman(callStage) + "，我不判死不重载，交给通话状态机处理" +
                        " | 第" + callAttempt + "轮 已等=" + callWaitedSecs() + "s")
                }
                healthy = false
                return@post
            }
            val was = healthy
            healthy = false; healthReason = reason; NailongPhase.errorReason = reason; pageReady = true // 轮询继续跑,好探恢复
            if (was || borrowed) {
                Log.w(TAG, "page dead: " + reason + " cardWanted=" + cardWanted)
                RunLog.w("网页", "官网页面死了（" + reason + "），我拦下来自动退避重载，不会把灰错误页摊给你")
                DiagProbe.run(web, "页面判死:" + reason)
            }
            // s241:用户在网页停留阅读,判死也不自动退出/重载打断;退了再修
            if (borrowed) RunLog.w("网页", "页面判死但你在网页停留,不自动退出不重载")
            else if (schedule) scheduleReload()
        }
    }

    private fun markHealthy(how: String) {
        if (healthy) { lastHealthyAt = System.currentTimeMillis(); return }
        healthy = true; healthReason = "ok"; emptySince = 0L; emptyProbeStage = 0
        NailongPhase.errorReason = ""
        lastHealthyAt = System.currentTimeMillis()
        Log.i(TAG, "page healthy via " + how + " after reloads=" + reloadAttempts +
            " cardWanted=" + cardWanted + " pendingCall=" + pendingCall)
        RunLog.i("网页", "官网页面回来了（" + how + "） | 重载过=" + reloadAttempts +
            "次 通话=" + stageHuman(callStage))
        reloadAttempts = 0
        main.post {
            if (cardWanted && NailongSession.showing && !borrowed) revealWeb("页面恢复自动上屏") {}
            // 健康了不等于可拨（洞四）：通话钮还没渲染就抢跑，只会把找钮的
            // 倒计时浪费在空白期。看门狗每秒查 callable()，钮一出来立刻拨。
            if (callActive() && callable()) dialNow(callGen)
            SendQueue.onPageReady(how)
        }
    }

    /** 退避重载:2/5/10/20/40/60s封顶,同一时间只排一次。服务端持续502时就一直
     *  按60s探,不刷屏不耗电;恢复的那一轮轮询会自动接上长按通话。 */
    private fun scheduleReload() {
        if (reloadPending || FocusNotif.inCallNow || callActive()) return
        reloadPending = true
        val delays = longArrayOf(2000, 5000, 10000, 20000, 40000, 60000)
        val d = delays[minOf(reloadAttempts, delays.size - 1)]
        reloadAttempts++
        Log.i(TAG, "reload scheduled in " + d + "ms attempt=" + reloadAttempts +
            " reason=" + healthReason)
        main.postDelayed({
            reloadPending = false
            if (healthy || FocusNotif.inCallNow || callActive()) return@postDelayed
            reloadNow("backoff")
        }, d)
    }

    private fun reloadNow(why: String) {
        // 红线收在这一处：通话期间绝不重载网页，调用方忘了查也掐不断 WebRTC
        if (FocusNotif.inCallNow) {
            RunLog.w("网页", "拦下一条通话中的重载请求（" + why + "），通话期间页面不许动")
            return
        }
        // s116队列非空默认禁重载;但页面已判死或UNKNOWN超龄时允许逃生,
        // 不被队列永久挡死(判死页发不出、未知条目重载后先对账不重发)
        val pageDead = !healthy && healthReason !in setOf("loading", "ok",
            "call-recovering", "rebuilding")
        if (SendQueue.pendingBlocksReload(pageDead)) {
            RunLog.w("网页", "队列还有没送达的,重载推迟（" + why + " 健康=" + healthReason + "）")
            main.postDelayed({ reloadNow(why + "-队列清后") }, 8000); return
        }
        if (SendQueue.hasPendingWork())
            RunLog.w("网页", "重载逃生放行（" + why + " 健康=" + healthReason +
                " 判死=" + pageDead + "）,队列条目保留、未知先对账")
        val wv = web ?: return
        // 时间戳先记,点亮那一两秒里别的调用方别再排一条重载
        loadingSince = System.currentTimeMillis(); emptySince = 0L
        lastReloadAt = loadingSince
        // 先点亮再重载(2026-12-21 18:44 定因):屏外 INVISIBLE 时
        // vis=hidden,官网只给骨架不渲染,恢复阶梯在 hidden 下反复
        // 重载越救越空;发送队列点亮后那次 visible 重载页面自己回来
        // 了。租约受保护:拨号中握到预算结束,发送队列收工缩不掉它
        wakeOffscreen("重载:" + why, { lit ->
            // 点亮期间可能已经接通,红线再查一次
            if (FocusNotif.inCallNow) {
                RunLog.w("网页", "点亮期间通话接通了,重载取消(" + why + ")")
                return@wakeOffscreen
            }
            if (web !== wv) return@wakeOffscreen   // 壳已经重建,旧实例别再载
            Log.i(TAG, "reload now (" + why + ") attempt=" + reloadAttempts)
            RunLog.i("网页", "点亮后重载官网页面(" + why + ") | 退避第" +
                reloadAttempts + "次 " + lit.take(90))
            try { wv.onResume(); wv.resumeTimers(); wv.loadUrl(HOME) }
            catch (e: Exception) { Log.w(TAG, "reload", e) }
        }, protectedMs = callWakeMs())
    }

    // ================= 通话状态机（2026-12-21 十四问，治实机诊断的四个洞） =================
    //
    // 旧写法四个洞，录屏全拍下来了（卡顿与通话连接/底稿-实机诊断）：
    //  洞一 点了通话钮就没人盯，按钮变转圈/被盖住/点击被吞，就无限期「正在接通」；
    //  洞二 健康检查不认通话意图，拨号后页面 15 秒读不到胶囊就亲手重载掐连接；
    //  洞三 重复长按重复点，连接中界面里点到的可能是取消钮；
    //  洞四 健康标准任一指标即恢复，胶囊先渲染、通话钮还没出来就抢跑拨号。
    //
    // 现在拨号是有始有终的状态机：准备 → 拨号 → 等接通 →（失败就降级）→ 明说。
    // 降级阶梯每级只试一次：软拨号 → 重载再拨 → 重建 WebView 再拨 → 明说连不上
    // 并给出口。总预算封顶 90 秒，看门狗在原生侧独立跑（不搭轮询，页面卡死
    // 轮询不回话时它照样到点）。意图存续期间恢复权全归状态机，健康检查只记录
    // 不判死。重复长按只拉回前台。拨号门槛是「可拨」（名字和通话钮都在），
    // 不是「看着健康」。
    private enum class CallStage { IDLE, PREPARING, DIALING, WAITING, RECOVERING, FAILED }

    @Volatile private var callStage = CallStage.IDLE
    @Volatile private var callGen = 0          // 代次号：旧回调迟到也不许动新一轮的状态
    @Volatile private var callAttempt = 0      // 1=软拨号 2=重载再拨 3=重建再拨
    @Volatile private var callStartedAt = 0L
    @Volatile private var stageSince = 0L
    @Volatile private var clickedAt = 0L
    @Volatile private var lastClickAt = 0L
    @Volatile private var callFailure = ""     // 给人看的失败一句，FAILED 时才有
    @Volatile private var lastEscalateWhy = ""
    @Volatile private var callWatchdogOn = false

    // 轮询喂的「可拨」证据：名字和通话钮各自最后一次被读到的时刻
    @Volatile private var lastNameAt = 0L
    @Volatile private var lastCallBtnAt = 0L
    @Volatile private var loginPageNow = false
    @Volatile private var lastPollOkAt = 0L
    @Volatile private var hardDeadRounds = 0
    @Volatile private var lastHeartbeatLog = ""
    @Volatile private var lastFrameAt = 0L
    @Volatile var zombieNotice = ""   // 判死后给长按页的人话,重拨开始就清
    // s247 挂断优先:用户亲手挂断=终态,立刻清意图、作废排队重拨,心跳判死
    // 只清状态不重拨,直到用户亲手再点通话/长按自动通话才解除。不等页面回执。
    @Volatile private var userEndedCall = false
    @Volatile private var zombieRedials = 0   // 连续僵尸自动重拨计数,上限2,假接通不清零
    @Volatile private var liveStableSince = 0L // 心跳真LIVE稳定满10秒才清重拨计数
    // s255 判死闩:判死后陈旧DOM inCall(挂断钮还在但pc全关)不再采信,
    // 防状态2.7秒一轮翻面。DOM变false/真连接/亲手再拨才解除。
    @Volatile private var deadLatchAt = 0L
    @Volatile private var deadLatchSuppressed = 0
    @Volatile private var deadLatchLogAt = 0L
    // s277 假通话：最近一轮心跳实物证据 + 进程起点。重启恢复的陈旧
    // DOM 挂断钮不算真连接；麦恢复/挂断清理/面板显示共用这份证据。
    private val processStartedAt = System.currentTimeMillis()
    @Volatile private var lastPcStates: List<String> = emptyList()
    @Volatile private var lastMicTracks: List<String> = emptyList()
    @Volatile private var lastLevelAgeMs = -1L
    @Volatile private var lastPcLiveAt = 0L
    // s264 显式通话意图:亲手点通话/重拨或开关授权才置真;陈旧inCallNow不算
    @Volatile private var explicitCallIntent = false

    private fun callActive(): Boolean =
        callStage == CallStage.PREPARING || callStage == CallStage.DIALING ||
        callStage == CallStage.WAITING || callStage == CallStage.RECOVERING

    /** 给长按页读的：现在在哪一档。FAILED 时页面必须先看 callFailureText()。 */
    fun callStageName(): String = when {
        FocusNotif.inCallNow -> "in-call"
        else -> callStage.name.lowercase()
    }

    /** 失败的人话，没失败就是空。非空时页面别再说「正在接通」，把这句和出口一起给。 */
    fun callFailureText(): String = if (callStage == CallStage.FAILED) callFailure else ""

    /** 当前阶段的人话（第几轮、等了多久），横幅/顶栏直接用，不用自己猜。 */
    fun callStageText(): String {
        val now = System.currentTimeMillis()
        val secs = if (callStartedAt > 0) (now - callStartedAt) / 1000 else 0
        return when (callStage) {
            CallStage.PREPARING ->
                if (loginPageNow && now - lastNameAt > 4000) "官网好像要重新登录，我确认一下…"
                else "等官网页面准备好，通话钮出来我立刻拨（已等 " + secs + " 秒）"
            CallStage.DIALING -> "在点官网的通话钮（第 " + callAttempt + " 轮，已等 " + secs + " 秒）"
            CallStage.WAITING -> "通话钮点到了，等官网接通（第 " + callAttempt +
                " 轮，已等 " + secs + " 秒，超时我会自己换一招）"
            CallStage.RECOVERING -> if (callAttempt >= 3)
                "前两轮没接通，我重建了网页壳再拨最后一轮（已等 " + secs + " 秒）"
            else "这一轮没接通，我刷新页面重新拨（已等 " + secs + " 秒）"
            CallStage.FAILED -> callFailure
            CallStage.IDLE -> ""
        }
    }

    fun callAttemptNo(): Int = callAttempt
    fun callWaitedSecs(): Long =
        if (callStartedAt > 0) (System.currentTimeMillis() - callStartedAt) / 1000 else 0

    /** 页面真可拨：最近一轮轮询里名字和通话钮都在。胶囊文字先出来不算。 */
    private fun callable(): Boolean {
        val now = System.currentTimeMillis()
        return healthy && now - lastNameAt < 4000 && now - lastCallBtnAt < 4000
    }

    /** 用户点「立刻再试一次」：失败后是新一轮；还在拨就别傻等，立刻换下一招。 */
    /** s144 文件卡点按下载：复用 WebDownload 通道落 Download。 */
    /** s232:fetch结果必须经JS桥回传——evaluateJavascript不等Promise,
     *  async IIFE的返回值被序列化成{},摘录/预览曾整页{}。 */
    private val fetchSeq = java.util.concurrent.atomic.AtomicLong(0)
    private val fetchTextCbs = java.util.concurrent.ConcurrentHashMap<String, (String?) -> Unit>()
    private val fetchByteCbs = java.util.concurrent.ConcurrentHashMap<String, (java.io.File?) -> Unit>()
    private val fetchByteFiles = java.util.concurrent.ConcurrentHashMap<String, Pair<java.io.File, java.io.FileOutputStream>>()

    inner class FetchBridge {
        @android.webkit.JavascriptInterface
        fun text(id: String, t: String) {
            val cb = fetchTextCbs.remove(id) ?: return
            main.post { cb(t.ifEmpty { null }) }
        }
        @android.webkit.JavascriptInterface
        fun fail(id: String) {
            fetchTextCbs.remove(id)?.let { cb -> main.post { cb(null) } }
            fetchByteCbs.remove(id)?.let { cb -> main.post { cb(null) } }
            fetchByteFiles.remove(id)?.let { try { it.second.close() } catch (e: Exception) {} }
        }
        @android.webkit.JavascriptInterface
        fun bytesChunk(id: String, b64: String) {
            val pair = fetchByteFiles[id] ?: return
            try { pair.second.write(android.util.Base64.decode(b64, android.util.Base64.DEFAULT)) }
            catch (e: Exception) { RunLog.w("文件卡", "取字节分片写失败:" + e.javaClass.simpleName) }
        }
        @android.webkit.JavascriptInterface
        fun bytesEnd(id: String) {
            val pair = fetchByteFiles.remove(id)
            try { pair?.second?.close() } catch (e: Exception) {}
            val cb = fetchByteCbs.remove(id) ?: return
            val f = pair?.first
            main.post { cb(if (f != null && f.length() > 0) f else null) }
        }
    }

    private fun mimeFor(name: String): String =
        android.webkit.MimeTypeMap.getSingleton()
            .getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
            ?: if (name.endsWith(".md", true) || name.endsWith(".markdown", true))
                "text/markdown" else "application/octet-stream"

    private fun shareLocalFile(name: String, src: java.io.File) {
        Thread {
            try {
                val dir = java.io.File(ctx.filesDir, "shared").apply { mkdirs() }
                val safe = name.replace(Regex("[^\\w.\\-\\u4e00-\\u9fff ]"), "_")
                val f = java.io.File(dir, safe)
                if (src.absolutePath != f.absolutePath) src.copyTo(f, overwrite = true)
                val uri = LogFileProvider.sharedUriFor(safe)
                val send = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                    type = mimeFor(safe)
                    putExtra(android.content.Intent.EXTRA_STREAM, uri)
                    addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                main.post {
                    ctx.startActivity(android.content.Intent.createChooser(send, "共享到其他软件打开")
                        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                }
            } catch (e: Exception) {
                main.post { android.widget.Toast.makeText(ctx,
                    "共享失败:" + e.message, android.widget.Toast.LENGTH_LONG).show() }
            }
        }.apply { isDaemon = true; start() }
    }

    /** s205:共享到其他软件打开。s232:正文在手直接共享正文;
     *  无地址无正文点网页卡兜底;有地址桥回传取字节。 */
    fun shareFile(name: String, url: String, text: String = "", msgId: String = "") {
        if (text.isNotBlank()) {
            main.post { android.widget.Toast.makeText(ctx,
                "正在准备「" + name + "」…", android.widget.Toast.LENGTH_SHORT).show() }
            Thread {
                val dir = java.io.File(ctx.filesDir, "shared").apply { mkdirs() }
                val safe = name.replace(Regex("[^\\w.\\-\\u4e00-\\u9fff ]"), "_")
                val f = java.io.File(dir, safe)
                f.writeText(text, Charsets.UTF_8)
                shareLocalFile(name, f)
            }.apply { isDaemon = true; start() }
            return
        }
        if (url.startsWith("card://")) {
            extractCardText(name, msgId) { t ->
                if (!t.isNullOrBlank()) shareFile(name, url, t, msgId)
                else clickWebCard(name, msgId) { ok ->
                    if (!ok) main.post { android.widget.Toast.makeText(ctx,
                        "这张卡网页没给地址,正文也没取到,共享不了;到网页端长按它能下载",
                        android.widget.Toast.LENGTH_LONG).show() }
                }
            }
            return
        }
        main.post { android.widget.Toast.makeText(ctx,
            "正在准备「" + name + "」…", android.widget.Toast.LENGTH_SHORT).show() }
        fetchFileBytes(name, url) { file ->
            if (file == null) main.post { android.widget.Toast.makeText(ctx,
                "共享没取到文件,点下载钮可直接下载", android.widget.Toast.LENGTH_SHORT).show() }
            else shareLocalFile(name, file)
        }
    }

    /** s209 通用取字节给全类型预览/缩略图:同源fetch带登录态,缓存私有preview/,32MB封顶。
     *  s232:分片经MuseFetch桥回传,不再靠Promise返回值(那是{})。 */
    fun fetchFileBytes(name: String, url: String, capBytes: Int = 33554432,
                       cb: (java.io.File?) -> Unit) {
        if (url.startsWith("card://") || url.isBlank()) { cb(null); return }
        main.post {
            val wv = web ?: run { cb(null); return@post }
            val dir = java.io.File(ctx.filesDir, "preview").apply { mkdirs() }
            val safe = name.replace(Regex("[^\\w.\\-\\u4e00-\\u9fff ]"), "_")
            val cache = java.io.File(dir, Integer.toHexString(url.hashCode()) + "-" + safe)
            if (cache.exists() && cache.length() > 0) { cb(cache); return@post }
            val id = "b" + fetchSeq.incrementAndGet()
            fetchByteCbs[id] = cb
            try { fetchByteFiles[id] = cache to java.io.FileOutputStream(cache) }
            catch (e: Exception) { fetchByteCbs.remove(id); cb(null); return@post }
            main.postDelayed({
                if (fetchByteCbs.remove(id) != null) {
                    fetchByteFiles.remove(id)?.let { try { it.second.close() } catch (e: Exception) {} }
                    RunLog.w("文件卡", "取字节超时 id=" + id)
                    cb(null)
                }
            }, 60000)
            val js = "(async()=>{try{var r=await fetch(" + org.json.JSONObject.quote(url) +
                ",{credentials:'include'});if(!r.ok)throw 0;var b=await r.arrayBuffer();" +
                "if(b.byteLength>" + capBytes + ")throw 0;var u=new Uint8Array(b);" +
                "for(var i=0;i<u.length;i+=393216){var s='';" +
                "for(var j=i;j<Math.min(i+393216,u.length);j+=32768)" +
                "s+=String.fromCharCode.apply(null,u.subarray(j,Math.min(j+32768,u.length)));" +
                "window.MuseFetch.bytesChunk(" + org.json.JSONObject.quote(id) + ",btoa(s));}" +
                "window.MuseFetch.bytesEnd(" + org.json.JSONObject.quote(id) +
                ");}catch(e){try{window.MuseFetch.fail(" + org.json.JSONObject.quote(id) + ");}catch(_){}}})()"
            wv.evaluateJavascript(js, null)
        }
    }

    fun fetchFileText(url: String, cb: (String?) -> Unit) {
        if (url.startsWith("card://") || url.isBlank()) { cb(null); return }
        main.post {
            val wv = web ?: run { cb(null); return@post }
            val id = "t" + fetchSeq.incrementAndGet()
            fetchTextCbs[id] = cb
            main.postDelayed({
                if (fetchTextCbs.remove(id) != null) {
                    RunLog.w("文件卡", "取正文超时 id=" + id); cb(null) }
            }, 30000)
            val js = "(async()=>{try{var r=await fetch(" + org.json.JSONObject.quote(url) +
                ",{credentials:'include'});if(!r.ok)throw 0;" +
                "var ct=(r.headers.get('content-type')||'');" +
                "if(/text.html/i.test(ct)&&!/markdown|text.plain|octet-stream/i.test(ct))throw 0;" +
                "var t=await r.text();if(/^\\s*<!doctype html/i.test(t))throw 0;" +
                "window.MuseFetch.text(" + org.json.JSONObject.quote(id) +
                ",t.slice(0,524288));}catch(e){try{window.MuseFetch.fail(" +
                org.json.JSONObject.quote(id) + ");}catch(_){}}})()"
            wv.evaluateJavascript(js, null)
        }
    }

    /** s232 无地址无正文的真兜底:点网页端卡面,再点下载菜单项,
     *  页面触发的下载由DownloadListener拦截并用真名落盘。 */
    fun clickWebCard(name: String, msgId: String, done: (Boolean) -> Unit) {
        main.post {
            val wv = web ?: run { done(false); return@post }
            WebDownload.expectName(name)
            android.widget.Toast.makeText(ctx,
                "网页没给地址,我点开网页卡帮你下「" + name + "」…",
                android.widget.Toast.LENGTH_SHORT).show()
            val stem = name.substringBeforeLast('.')
            val js = "(function(){try{" +
                "var mid=" + org.json.JSONObject.quote(msgId) + ";" +
                "var stem=" + org.json.JSONObject.quote(stem) + ";" +
                "var scope=document;" +
                "if(mid){var m=document.querySelector('[data-message-id=\"'+mid.replace(/\"/g,'')+'\"]');" +
                "if(m)scope=m;}" +
                "var btns=scope.querySelectorAll('button,[role=button],a[href],[data-file-id],[data-attachment-id],div,span');" +
                "var best=null,bestLen=1e18;" +
                "for(var i=0;i<btns.length;i++){var t=(btns[i].innerText||btns[i].textContent||'').trim();" +
                "if(t.length>300)continue;" +
                "if((stem&&t.indexOf(stem)>=0)||/\\b(MD|MARKDOWN|PDF|DOCX?|XLSX?|PPTX?|TXT|CSV|JSON|ZIP)\\b/i.test(t))" +
                "{if(t.length<bestLen){bestLen=t.length;best=btns[i];}}}" +
                "if(!best)return 'nocard';" +
                "best.click();" +
                "setTimeout(function(){try{var items=document.querySelectorAll('button,[role=menuitem],[role=button],a');" +
                "for(var j=0;j<items.length;j++){var tx=(items[j].innerText||items[j].textContent||'').trim();" +
                "if(/下载为\\s*Markdown|Download as Markdown/i.test(tx)){items[j].click();return;}}" +
                "for(var k=0;k<items.length;k++){var ty=(items[k].innerText||items[k].textContent||'').trim();" +
                "if(/^(下载|Download)$/i.test(ty)){items[k].click();return;}}}catch(e){}},900);" +
                "return 'clicked';}catch(e){return 'err';}})()"
            wv.evaluateJavascript(js) { v ->
                val r = try { org.json.JSONArray("[" + (v ?: "null") + "]").optString(0) }
                    catch (e: Exception) { "" }
                RunLog.i("文件卡", "点网页卡兜底 结果=" + r + " nameLen=" + name.length)
                done(r == "clicked")
            }
        }
    }


    // s240:正文不在消息DOM,点开卡预览层才渲染。程序化点卡→等预览层
    // →Turndown式提取→关预览层,经MuseFetch桥回传。缓存防重复点。
    private val cardTextCache = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val cardTextWaiters = java.util.concurrent.ConcurrentHashMap<String,
        MutableList<(String?) -> Unit>>()
    fun extractCardText(name: String, msgId: String, cb: (String?) -> Unit) {
        val key = msgId + "|" + name
        cardTextCache[key]?.let { cb(it); return }
        synchronized(cardTextWaiters) {
            val w = cardTextWaiters[key]
            if (w != null) { w.add(cb); return }
            cardTextWaiters[key] = mutableListOf(cb)
        }
        fun done(t: String?) {
            val ws = synchronized(cardTextWaiters) { cardTextWaiters.remove(key) }
            if (!t.isNullOrBlank()) cardTextCache[key] = t
            RunLog.i("文件卡", "预览层提取 nameLen=" + name.length +
                " textLen=" + (t?.length ?: 0))
            ws?.forEach { it(t) }
        }
        main.post {
            val wv = web ?: run { done(null); return@post }
            val id = "x" + fetchSeq.incrementAndGet()
            fetchTextCbs[id] = { t -> done(t) }
            main.postDelayed({
                if (fetchTextCbs.remove(id) != null) {
                    RunLog.w("文件卡", "预览层提取超时"); done(null) }
            }, 20000)
            val stem = name.substringBeforeLast('.')
            val js = "(function(){try{" +
                "var mid=" + org.json.JSONObject.quote(msgId) + ";" +
                "var stem=" + org.json.JSONObject.quote(stem) + ";" +
                "var id=" + org.json.JSONObject.quote(id) + ";" +
                "function fail(){try{window.MuseFetch.fail(id);}catch(e){}}" +
                "var scope=document;" +
                "if(mid){var m=document.querySelector('[data-message-id=\"'+mid.replace(/\"/g,'')+'\"]');if(m)scope=m;}" +
                "var els=scope.querySelectorAll('button,[role=button],a[href],[data-file-id],[data-attachment-id],div,span');" +
                "var best=null,bestLen=1e18;" +
                "for(var i=0;i<els.length;i++){var t=(els[i].innerText||els[i].textContent||'').trim();" +
                "if(t.length<2||t.length>300)continue;" +
                "if(stem&&t.indexOf(stem)>=0&&t.length<bestLen){bestLen=t.length;best=els[i];}}" +
                "if(!best){fail();return;}" +
                "best.click();" +
                "function inline(n){var s='';for(var i=0;i<n.childNodes.length;i++){var c=n.childNodes[i];" +
                "if(c.nodeType===3){s+=c.nodeValue;continue;}if(c.nodeType!==1)continue;var tg=c.tagName;" +
                "if(/^(SCRIPT|STYLE|BUTTON|SVG|NOSCRIPT)$/.test(tg))continue;" +
                "if(tg==='BR'){s+='\\n';continue;}" +
                "if(tg==='STRONG'||tg==='B'){s+='**'+inline(c)+'**';continue;}" +
                "if(tg==='CODE'){s+='`'+(c.textContent||'')+'`';continue;}" +
                "if(tg==='A'){s+=inline(c);continue;}s+=inline(c);}return s;}" +
                "function toMd(root){var out=[];" +
                "function walk(n){for(var i=0;i<n.children.length;i++){var c=n.children[i],tg=c.tagName;" +
                "if(/^(SCRIPT|STYLE|BUTTON|SVG|NOSCRIPT|INPUT|TEXTAREA|SELECT)$/.test(tg))continue;" +
                "if(/^H[1-6]$/.test(tg)){out.push('#'.repeat(+tg[1])+' '+inline(c).trim());continue;}" +
                "if(tg==='P'){var p=inline(c).trim();if(p)out.push(p);continue;}" +
                "if(tg==='PRE'){out.push('```\\n'+(c.textContent||'')+'\\n```');continue;}" +
                "if(tg==='LI'){var lt=inline(c).trim();if(lt)out.push('- '+lt);continue;}" +
                "if(tg==='TR'){var cells=[];for(var m=0;m<c.children.length;m++)cells.push(inline(c.children[m]).trim());" +
                "if(cells.join('').trim())out.push('| '+cells.join(' | ')+' |');continue;}" +
                "walk(c);}}" +
                "walk(root);return out.join('\\n\\n').trim();}" +
                "var tries=0;var iv=setInterval(function(){tries++;" +
                "var nodes=document.querySelectorAll('div,section,article');" +
                "var bb=null,bl=1e18;" +
                "for(var i=0;i<nodes.length;i++){var n=nodes[i];" +
                "if(n.closest&&n.closest('[data-message-id]'))continue;" +
                "var h1=n.querySelector('h1'),h2=n.querySelector('h2'),p=n.querySelector('p,li,pre');" +
                "if(!(h1||(h2&&p)))continue;" +
                "var len=(n.textContent||'').trim().length;" +
                "if(len<40||len>300000)continue;" +
                "if(len<bl){bl=len;bb=n;}}" +
                "if(bb||tries>24){clearInterval(iv);var txt=bb?toMd(bb):'';" +
                "try{document.dispatchEvent(new KeyboardEvent('keydown',{key:'Escape',bubbles:true}));}catch(e){}" +
                "setTimeout(function(){try{var ds=document.querySelectorAll('[role=dialog] button');" +
                "for(var j=0;j<ds.length;j++){var al=(ds[j].getAttribute('aria-label')||'');" +
                "if(/关闭|close/i.test(al)){ds[j].click();break;}}}catch(e){}},400);" +
                "if(txt.length>=40){try{window.MuseFetch.text(id,txt.slice(0,262144));}catch(e){fail();}}" +
                "else fail();}},350);" +
                "}catch(e){try{window.MuseFetch.fail(" + org.json.JSONObject.quote(id) + ");}catch(_){}}})()"
            wv.evaluateJavascript(js, null)
        }
    }

    fun downloadFile(name: String, url: String, text: String = "", msgId: String = "") {
        // s232:正文在手按真名落Download,不再toast死路
        if (text.isNotBlank()) {
            WebDownload.saveBytes(ctx, name, text.toByteArray(Charsets.UTF_8), mimeFor(name))
            return
        }
        if (url.startsWith("card://")) {
            extractCardText(name, msgId) { t ->
                if (!t.isNullOrBlank()) downloadFile(name, url, t, msgId)
                else clickWebCard(name, msgId) { ok ->
                    if (!ok) main.post { android.widget.Toast.makeText(ctx,
                        "这张卡网页没给地址,正文也没取到,暂时下不了;到网页端长按它能下载",
                        android.widget.Toast.LENGTH_LONG).show() }
                }
            }
            return
        }
        main.post {
            val wv = web
            if (wv == null) {
                RunLog.w("下载", "文件卡点按时网页不在，下载没起成")
                try { android.widget.Toast.makeText(ctx,
                    "网页还没准备好，这个文件暂时下不了", android.widget.Toast.LENGTH_LONG).show()
                } catch (ignored: Exception) {}
            } else WebDownload.download(ctx, wv, url, name)
        }
    }


    fun retryNow() {
        userEndedCall = false; zombieRedials = 0; deadLatchAt = 0L   // s247/s255 你亲手再试,解除挂断终态与判死闩
        explicitCallIntent = true   // s264 亲手来源
        main.post {
            RunLog.i("通话", "你点了立刻再试一次 | 阶段=" + callStage + " 健康=" + healthReason)
            if (FocusNotif.inCallNow) return@post
            if (callActive()) escalate("你点了再试，我不等这一轮超时了", callGen)
            else startCall("你点的再试一次")
        }
    }

    /** 明确取消通话意图才调（挂断）。收起/系统藏窗不调，通话转岛继续。 */
    fun cancelPendingCall() {
        if (callActive() || pendingCall)
            RunLog.i("通话", "通话意图明确取消了（挂断） | 阶段=" + callStage)
        callGen++
        callStage = CallStage.IDLE; callFailure = ""; callAttempt = 0; callStartedAt = 0L
        pendingCall = false; dialing = false; cardWanted = false; explicitCallIntent = false
        releaseCallWake()
        NailongPhase.callIntent = false
        try { ctx.getSharedPreferences("call_intent_persist", 0).edit().putBoolean("want", false).apply() } catch (ignored: Exception) {}
    }

    /** 长按/点岛回页：要通话。已经在拨就只拉回前台，绝不再点（洞三）。 */
    fun clickCall(source: CallSource) {
        // s264 自动来源纵深防御:开关关着一律拒绝,不清挂断终态/判死闩
        if (!WakeCallPolicy.autoSourceAllowed(source, AppPrefs.autoCall(ctx))) {
            RunLog.i("通话", "自动通话关着,拒绝自动拨号 | 来源=" + source)
            return
        }
        explicitCallIntent = true   // 亲手或开关授权,才算显式意图
        userEndedCall = false; zombieRedials = 0; deadLatchAt = 0L   // s247/s255 你亲手要通话,解除挂断终态与判死闩
        if (LockGate.blocked(ctx, "clickCall")) return
        lateHangUntil = 0L   // 用户又要通话了，上一轮的迟到挂断盯防作废
        main.post {
            if (FocusNotif.inCallNow) {
                NailongPhase.callIntent = true
                return@post
            }
            if (callActive()) {
                RunLog.i("通话", "又长按了一次，通话还在" + stageHuman(callStage) +
                    "，我只把页面拉回来，没有再点通话钮 | 第" + callAttempt +
                    "轮 已等=" + callWaitedSecs() + "s")
                return@post
            }
            startCall("长按")
        }
    }

    private fun stageHuman(s: CallStage): String = when (s) {
        CallStage.PREPARING -> "等页面准备"
        CallStage.DIALING -> "拨号"
        CallStage.WAITING -> "等接通"
        CallStage.RECOVERING -> "恢复重拨"
        CallStage.FAILED -> "失败"
        CallStage.IDLE -> "空闲"
    }

    private fun startCall(why: String) {
        if (userEndedCall) {   // s247 自动来源不许越过你的挂断;亲手来源进来前已解除
            RunLog.i("通话", "你已挂断,拒绝自动拨号 | 来源=" + why)
            return
        }
        val now = System.currentTimeMillis()
        callGen++; val gen = callGen
        callAttempt = 1; callStartedAt = now; stageSince = now; clickedAt = 0L
        callFailure = ""; lastEscalateWhy = ""
        pendingCall = true; NailongPhase.callIntent = true
        try { ctx.getSharedPreferences("call_intent_persist", 0).edit()
            .putBoolean("want", true).putLong("at", now).apply() } catch (ignored: Exception) {}
        NailongPhase.errorReason = ""
        callStage = CallStage.PREPARING
        RunLog.i("通话", why + "要通话，我开始拨，总预算 90 秒，超时我会明说不会一直转圈" +
            " | 健康=" + healthReason + " 可拨=" + callable() + " 登录页=" + loginPageNow)
        // 准备期先点亮(五板斧05纠偏1):页面健康但 hidden 下官网没渲染
        // 出通话钮时,旧路不重载也不点亮,干等看门狗25秒。租约握到预算
        wakeOffscreen("通话准备期", { lit ->
            if (lit.isNotEmpty()) RunLog.i("通话", "准备期点亮 | " + lit.take(110))
        }, protectedMs = callWakeMs())
        if (!healthy && now - lastReloadAt > 5000) {
            // 页面死着：不等退避，立刻重载，这一载不算一轮拨号
            RunLog.i("通话", "页面现在是「" + healthReason + "」，我先立刻重载，好了自动拨")
            reloadNow("call-dead-page")
        }
        armCallWatchdog()
        if (callable()) dialNow(gen)
    }

    /** 换下一招。阶梯用完或预算到顶，就明说失败，不留无限转圈（洞一的出口）。 */
    private fun escalate(why: String, gen: Int) {
        if (gen != callGen || !callActive()) return
        val now = System.currentTimeMillis()
        lastEscalateWhy = why
        if (callAttempt >= 3 || now - callStartedAt > CALL_BUDGET_MS - 8000) {
            failCall(gen, why)
            return
        }
        callAttempt++
        stageSince = now; clickedAt = 0L; dialing = false
        callStage = CallStage.RECOVERING
        DiagProbe.run(web, "第" + (callAttempt - 1) + "轮没接通")
        val attemptNow = callAttempt
        // 给探针 600ms 把死法拍完再重载，不然拍到的是新页面的空白期
        main.postDelayed({ if (gen == callGen && callStage == CallStage.RECOVERING &&
            callAttempt == attemptNow) doEscalate(why, gen) }, 600)
        armCallWatchdog()
    }

    private fun doEscalate(why: String, gen: Int) {
        if (callAttempt == 2) {
            RunLog.w("通话", why + "。我刷新页面重新拨，这是第 2 轮 | 已等=" + callWaitedSecs() + "s")
            healthy = false; healthReason = "call-recovering"
            lastNameAt = 0L; lastCallBtnAt = 0L
            if (borrowed) hideCardToOffscreen()
            reloadNow("call-ladder-2")
        } else {
            RunLog.w("通话", why + "。重载也没用，我把网页壳整个重建再拨最后一轮 | 已等=" +
                callWaitedSecs() + "s")
            healthy = false; healthReason = "call-recovering"
            lastNameAt = 0L; lastCallBtnAt = 0L
            rebuildWebView("call-ladder-3")
        }
    }

    private fun failCall(gen: Int, why: String, login: Boolean = false) {
        if (gen != callGen) return
        val secs = callWaitedSecs()
        callStage = CallStage.FAILED
        pendingCall = false; dialing = false
        // 意图撤掉：文案不再说「正在接通」，收起时守护录音也能正常恢复。
        // 失败状态留着，页面读 callFailureText() 给出口，你再长按就是新一轮。
        NailongPhase.callIntent = false
        callFailure = if (login)
            "官网要重新登录，通话拨不出去。你点「打开网页」登录一下，回来再长按就行。"
        else
            "这通没接通。我试了 " + callAttempt + " 轮（" +
            listOf("软拨号", "刷新再拨", "重建网页壳再拨").take(maxOf(callAttempt, 1)).joinToString("、") + "），" +
            "等了 " + secs + " 秒，最后一轮卡在：" + why +
            "。日志里记了每一步和页面形态。你可以再试一次，或者打开网页亲手拨。"
        releaseCallWake()
        RunLog.w("通话", "明说失败：" + callFailure + " | 健康=" + healthReason +
            " 可拨=" + callable())
        DiagProbe.run(web, "通话最终失败", force = true)
    }

    /** 接通了（轮询读到挂断钮时调）：状态机收工，数字进日志。 */
    private fun callConnected() {
        val secs = if (callStartedAt > 0)
            (System.currentTimeMillis() - callStartedAt) / 1000.0 else 0.0
        RunLog.i("通话", "接通了，第 " + maxOf(callAttempt, 1) + " 轮，从长按算起 " +
            String.format(java.util.Locale.US, "%.1f", secs) + " 秒")
        callStage = CallStage.IDLE; callFailure = ""
        pendingCall = false; dialing = false
        releaseCallWake()
        DiagProbe.run(web, "刚接通")
    }

    private fun armCallWatchdog() {
        if (callWatchdogOn) return
        callWatchdogOn = true
        main.postDelayed(callWatchdog, 1000)
    }

    /**
     * 看门狗独立于轮询跑：页面主线程卡死、轮询回调永远不来的时候，
     * 它照样到点换招或明说失败。探针看门狗全放原生侧就是这个意思。
     */
    private val callWatchdog = object : Runnable {
        override fun run() {
            if (!callActive()) { callWatchdogOn = false; return }
            val gen = callGen
            val now = System.currentTimeMillis()
            try {
                when {
                    FocusNotif.inCallNow -> callConnected()
                    now - callStartedAt > CALL_BUDGET_MS ->
                        failCall(gen, lastEscalateWhy.ifEmpty { "总预算 90 秒用完了" })
                    callStage == CallStage.PREPARING || callStage == CallStage.RECOVERING -> {
                        when {
                            callable() -> dialNow(gen)
                            loginPageNow && now - lastNameAt > 6000 &&
                                now - stageSince > 6000 -> failCall(gen, "登录页", login = true)
                            now - stageSince > 25000 ->
                                escalate("页面 25 秒没准备到可拨（健康=" + healthReason +
                                    "，名字=" + (now - lastNameAt < 4000) +
                                    "，通话钮=" + (now - lastCallBtnAt < 4000) + "）", gen)
                        }
                    }
                    callStage == CallStage.WAITING && clickedAt > 0 &&
                        now - clickedAt > 18000 ->
                        escalate("通话钮点到了，但 18 秒没出现挂断钮", gen)
                    callStage == CallStage.DIALING && now - stageSince > 16000 ->
                        escalate("找通话钮找了 16 秒没点成", gen)
                }
            } catch (e: Exception) { Log.w(TAG, "call watchdog", e) }
            if (callActive()) main.postDelayed(this, 1000) else callWatchdogOn = false
        }
    }

    /** 页面真可拨才点（洞四）。点完进 WAITING，有人盯接通，不再点完就走。 */
    private fun dialNow(gen: Int) {
        if (gen != callGen || dialing || FocusNotif.inCallNow) return
        if (callStage != CallStage.PREPARING && callStage != CallStage.RECOVERING) return
        val wv = web ?: return
        callStage = CallStage.DIALING; stageSince = System.currentTimeMillis()
        dialing = true
        var tries = 0
        fun attempt() {
            if (gen != callGen || callStage != CallStage.DIALING) { dialing = false; return }
            if (FocusNotif.inCallNow) { dialing = false; callConnected(); return }
            wv.evaluateJavascript(CALL_JS) { v ->
                if (gen != callGen || callStage != CallStage.DIALING) { dialing = false; return@evaluateJavascript }
                Log.i(TAG, "clickCall result=" + v + " try=" + tries + " attempt=" + callAttempt)
                when {
                    v != null && v.contains("clicked:") -> {
                        dialing = false
                        clickedAt = System.currentTimeMillis(); lastClickAt = clickedAt
                        callStage = CallStage.WAITING; stageSince = clickedAt
                        RunLog.i("通话", "通话钮点到了（" +
                            v.trim('"').substringAfter("clicked:").take(24) +
                            "），我在盯接通，18 秒没挂断钮就换一招 | 第" + callAttempt + "轮")
                        // 连接中界面长什么样一直没人见过，点完 3 秒拍一张形态
                        main.postDelayed({
                            if (gen == callGen && callStage == CallStage.WAITING)
                                DiagProbe.run(web, "点完通话3秒还没接通")
                        }, 3000)
                    }
                    v != null && v.contains("error:") -> {
                        dialing = false
                        escalate("通话钮带着上次错误（" +
                            v.trim('"').substringAfter("error:").take(24) + "）", gen)
                    }
                    tries < 11 -> { tries++; main.postDelayed({ attempt() }, 800) }
                    else -> {
                        dialing = false
                        escalate(if (v != null && v.contains("disabled:"))
                            "通话钮在但一直是禁用状态" else "页面看着可拨却点不到通话钮", gen)
                    }
                }
            }
        }
        // 先点亮再拨:hidden 下官网不渲染、定时器钳 1Hz,点到了也可能
        // 长不出挂断钮。阶段已经是 DIALING,看门狗不会重复进来;租约
        // 受保护握到拨号预算结束,接通/失败/取消时才收
        wakeOffscreen("拨号第" + callAttempt + "轮", { lit ->
            if (gen == callGen && callStage == CallStage.DIALING) {
                if (lit.isNotEmpty()) RunLog.i("通话", "拨号前" + lit.take(110))
                attempt()
            } else dialing = false
        }, protectedMs = callWakeMs())
    }

    /** 重建 WebView（渲染进程死和降级阶梯第三级共用）。Cookie 在，不用重新登录。 */
    private fun rebuildWebView(why: String) {
        val v = web
        // 租约先发、不同步探旧壳:渲染进程死掉时探针回调永远不来,等它
        // 重建就永远不发生。start() 建新壳时读租约,点亮着首载
        grantWake("重建:" + why, callWakeMs())
        RunLog.w("网页", "重建网页壳(" + why + "),登录态还在,不用重新登录;新壳点亮着首载")
        main.post {
            if (v != null) {
                try { (v.parent as? android.view.ViewGroup)?.removeView(v) } catch (ignored: Exception) {}
                try { webRoot?.let { (ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager).removeView(it) } } catch (ignored: Exception) {}
                try { v.destroy() } catch (ignored: Exception) {}
            }
            web = null; webRoot = null; started = false; borrowed = false; pageReady = false
            pollInFlight = false; pollInFlightSince = 0L
            healthy = false; healthReason = "rebuilding"
            start()
        }
    }

    /** 日志页手动探针 / 别块要拍页面形态时调这个，不用自己摸 WebView。 */
    fun runDiag(why: String) = DiagProbe.run(web, why, force = true)

    @Volatile private var borrowed = false
    // B 套通话坞常驻底部（14+78+8dp，键盘起来跟着走）。Session 在 insets
    // 监听里把这个数喂进来，网页卡内缩到坞上方，不然坞正好压官网输入框。
    @Volatile private var webBottomInsetPx = 0
    @Volatile private var webSafeLeftPx = 0
    @Volatile private var webSafeRightPx = 0
    fun setWebSafeInsets(left: Int, right: Int) {
        if (left == webSafeLeftPx && right == webSafeRightPx) return
        webSafeLeftPx = left; webSafeRightPx = right
        if (borrowed) main.post { if (borrowed) layoutCard() }
    }
    @Volatile private var cardW = 0
    @Volatile private var cardH = 0

    private var insetSettle: Runnable? = null
    @Volatile private var lastWinH = 0
    /** s153用户定方案:网页整块上移避键盘,高度不变。只改子视图上下
     *  margin 同步负移,连 updateViewLayout 都不碰窗——改窗几何顶掉
     *  IME 是键盘起落循环+吞字病根(日志实数)。 */
    /** s197网页避岛:岛垂进网页顶部约93px压住网页奶龙。岛几何不动,
     *  网页内容下移岛实高-状态栏+8dp(safe area,layout.md)。 */
    fun webTopInsetPx(): Int {
        val island = IslandGate.islandHeightPx
        if (island <= 0) return 0
        return (island - webTopPx() + (8 * ctx.resources.displayMetrics.density).toInt())
            .coerceAtLeast(0)
    }
    @Volatile private var lastTopInsetPx = -1
    fun refreshTopInset() {
        if (!borrowed) return
        val t = webTopInsetPx()
        if (kotlin.math.abs(t - lastTopInsetPx) <= 4) return
        lastTopInsetPx = t
        main.post { if (borrowed) applyInsetMargin() }
    }
    private fun applyInsetMargin() {
        val wv = web ?: return
        val lp = wv.layoutParams as? android.widget.FrameLayout.LayoutParams ?: return
        // s265键盘起时顶格:顶内缩清零,页面往上做大;键盘落恢复避岛
        val topInset = if (webBottomInsetPx > 0) 0 else webTopInsetPx(); lastTopInsetPx = topInset
        if (lp.topMargin != topInset || lp.bottomMargin != webBottomInsetPx) {
            lp.topMargin = topInset
            lp.bottomMargin = webBottomInsetPx
            wv.layoutParams = lp
        }
        if (lastWinH > 0) cardH = lastWinH
        RunLog.i("布局", "网页留键盘空间 底内缩=" + webBottomInsetPx +
            " h=" + cardH + " 窗高恒定=" + lastWinH)
    }
    fun setWebBottomInset(px: Int) {
        if (px == webBottomInsetPx) return
        val delta = kotlin.math.abs(px - webBottomInsetPx)
        webBottomInsetPx = px
        if (!borrowed) return
        // 大跳(键盘起落)立刻跟,小抖(候选条)等停稳160ms再落一次
        insetSettle?.let { main.removeCallbacks(it) }
        if (delta > 96) main.post { if (borrowed) applyInsetMargin() }
        else {
            val r = Runnable { if (borrowed) applyInsetMargin() }
            insetSettle = r; main.postDelayed(r, 160)
        }
    }

    /**
     * 网页态的几何：上沿贴岛的下沿，下沿停在通话坞上方，中间整块都是
     * 网页。旧版只给屏幕下 62%，顶上还压着一条返回/收起的文字栏，用户
     * 说「这个窗口很小，不够我点」。下沿的数还是会话按坞和键盘算好喂
     * 进来的（setWebBottomInset），官网输入框完整露在坞上方、手指点
     * 得到，键盘起来跟着同一对 insets 走。岛冻结布局没动，这里只读它
     * 实际多高。
     */
    /** 用户定版:网页顶到状态栏下面,键盘空间直接留出(bottomMargin正号缩可视区)。
     *  双负margin会把MATCH_PARENT子视图拉长2x inset,底边落屏外被键盘挡(v58病)。 */
    private fun webTopPx(): Int {
        val id = ctx.resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (id > 0) ctx.resources.getDimensionPixelSize(id)
            else (40 * ctx.resources.displayMetrics.density).toInt()
    }

    private fun layoutCard(): Boolean {
        val wv = web ?: return false
        val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val dm = ctx.resources.displayMetrics
        val top = webTopPx()
        // 真屏尺寸,不用 resources 的 dm:它扣掉状态栏和导航条(2026-12-21
        // 真机图:网页八成处就停,底下露出桌面,差的正是那两截)
        val real = android.graphics.Point(dm.widthPixels, dm.heightPixels)
        try {
            // s187:maximumWindowMetrics少算导航栏截,键盘落下底部半截;用物理真屏
            @Suppress("DEPRECATION") wm.defaultDisplay.getRealSize(real)
        } catch (ignored: Exception) {}
        // s153用户定方案:网页整块往上挪避开键盘,不缩网页高度。
        // 窗高恒定,子视图高恒定,只改上下 margin 同步负移(adjustPan同构)。
        val winH = (real.y - top).coerceAtLeast((160 * dm.density).toInt())
        val h = winH
        RunLog.i("布局", "网页几何 真屏=" + real.x + "x" + real.y + " dm=" + dm.widthPixels +
            "x" + dm.heightPixels + " top=" + top + " h=" + h + " 网页上移=" + webBottomInsetPx +
            " 窗高恒定=" + winH)
        // v39 键盘病根：这扇窗以前只有 LAYOUT_IN_SCREEN，没写
        // softInputMode（悬浮窗默认 adjustPan，键盘一来系统平移整窗）、
        // 也没 NOT_TOUCH_MODAL；更要命的是会话窗（层级 211000）在它
        // 上面且可聚焦，IME 目标一直是会话窗，点网页输入框键盘不弹、
        // 长按选字的浮动复制条也挂不上。会话侧网页态让出焦点
        // （NailongSession.setSessionFocusable），这里把模式写死：
        // ADJUST_NOTHING 不平移不缩放，避让靠 insets 手工内缩（已有）。
        val cardWidth = (real.x - webSafeLeftPx - webSafeRightPx).coerceAtLeast((160 * dm.density).toInt())
        val p = WindowManager.LayoutParams(cardWidth, winH,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT)
        p.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING or
            WindowManager.LayoutParams.SOFT_INPUT_STATE_UNSPECIFIED
        p.gravity = Gravity.TOP or Gravity.START
        p.x = webSafeLeftPx; p.y = top; p.alpha = 1f // s112左右安全区(挖孔)
        cardW = cardWidth; cardH = h; lastWinH = winH
        predictiveReset()
        val root = webRoot ?: return false
        root.alpha = 1f
        wv.alpha = 1f; wv.visibility = View.VISIBLE
        wv.layoutParams = android.widget.FrameLayout.LayoutParams(
            android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
            android.widget.FrameLayout.LayoutParams.MATCH_PARENT).apply {
            topMargin = if (webBottomInsetPx > 0) 0 else webTopInsetPx(); bottomMargin = webBottomInsetPx }
        wm.updateViewLayout(root, p)
        // exclusion 照样设，免费的：探针判断 HyperOS 大概率不认（左右边缘
        // 归小米 FSG），认了是赚、不认不亏，正确性不押在它身上。AOSP 每边
        // 最多认 200dp 高，所以只盖中段，整条设了反而整条被忽略
        try {
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                val band = (EdgeGestures.EDGE_DP * dm.density).toInt()
                val half = (100 * dm.density).toInt()
                val mid = h / 2
                wv.systemGestureExclusionRects = listOf(
                    android.graphics.Rect(0, maxOf(0, mid - half), band, minOf(h, mid + half)),
                    android.graphics.Rect(real.x - band, maxOf(0, mid - half),
                        real.x, minOf(h, mid + half)))
            }
        } catch (ignored: Exception) {}
        return true
    }

    /**
     * 边缘手势挂在 WebView 自己身上。网页是独立悬浮窗，会话根视图根本
     * 收不到它的触摸，在会话里写手势带是摆设。判定前一串触摸原样归网页
     * （监听返回 false），判定成立才给网页补一记 CANCEL 并接管，所以
     * 带里的正常点按和纵向滚动都不受影响。
     *
     * 探针日志一起带上，只记数不打扰：离边 72dp 内的起手和取消进日志，
     * 真机贴边滑几下就能量出 FSG 吃多宽（日志里有 DOWN 就是到了奶龙，
     * CANCEL 是到了又被抢走，什么都没有就是输入层吃掉了）。
     */
    private fun installEdgeGestures(wv: WebView) {
        // v30 定因(19:39 真机日志):进网页后左右/下滑零条 DOWN 进判定层,
        // 原生带40dp、网页带56dp、探针72dp 全没收到——用户是从屏幕中间
        // 滑的,判定带只守边缘。唯一退出是误触坞旁空白。改法:横滑全屏
        // 认(长距离+横向占优,防误伤横向滚动),下滑认顶部区、上滑认
        // 底部区(纵向全屏会杀聊天滚动),边缘带保留快认。DOWN/UP 全量
        // 记日志,下次失败能直接量起手位置和位移。
        var downX = 0f; var downY = 0f; var downAt = 0L
        var state = 0   // 0=待判 1=已接管 2=已放行整串
        var longHeld = false   // 按住过长按线=选字起手，整串放行
        var sendingCancel = false
        var previewingWeb = false // v50 18dp只预览不锁
        wv.setOnTouchListener { _, e ->
            if (!borrowed || sendingCancel) return@setOnTouchListener false
            val d = ctx.resources.displayMetrics.density
            val xDp = e.rawX / d; val yDp = e.rawY / d
            val widthDp = (if (cardW > 0) cardW else ctx.resources.displayMetrics.widthPixels) / d
            val topDp = 92f; val hDp = (if (cardH > 0) cardH else 0) / d
            var predDirLocal = 1
            fun claim(why: String, dx: Float, dy: Float): Boolean {
                // s68:方向锁定≠立刻退出。先给网页补 CANCEL 接管触摸串，
                // 之后跟手 predictiveProgress，松手过线才 predictiveCommit
                state = 3
                predDirLocal = when {
                    why.contains("底部") -> 0
                    dx > 0 -> 1
                    else -> -1
                }
                sendingCancel = true
                try {
                    val c = android.view.MotionEvent.obtain(e)
                    c.action = android.view.MotionEvent.ACTION_CANCEL
                    wv.dispatchTouchEvent(c); c.recycle()
                } catch (ignored: Exception) {}
                sendingCancel = false
                RunLog.i("按钮", "预测返回方向锁定 " + why + " 起手=(" +
                    (downX / d).toInt() + "," + (downY / d).toInt() + ")dp 位移=(" +
                    dx.toInt() + "," + dy.toInt() + ")dp 跟手中")
                predictiveProgress(predDirLocal,
                    if (predDirLocal == 0) -dy else kotlin.math.abs(dx))
                return true
            }
            fun judgeAll(dx: Float, dy: Float): String? {
                // v39 复制病根之二：选字拖手柄/编辑框里横拖光标都是
                // 横移 48dp+，以前全被全屏横滑判成退出、给网页补
                // CANCEL，选区当场没了。页面报了选字/编辑中就让行，
                // 退出还有边缘带、坞、返回键三条路。
                if (selectionActive) return null
                val ax = kotlin.math.abs(dx); val ay = kotlin.math.abs(dy)
                val sx = downX / d; val sy = downY / d
                // s265:底部上滑单独放行,editableFocused只让行横滑(旧写法全堵死上滑)
                if (hDp > 0 && sy >= topDp + hDp - 64f && dy <= -64f &&
                    ay >= 1.8f * ax) return "底部边缘上滑"
                if (editableFocused) return null
                // 边缘带快认:离左右边72dp内,朝里16dp成立(原判定表)
                val band = EdgeGestures.bandOf(sx, widthDp)
                if (band != null && EdgeGestures.judge(band, dx, dy) ==
                    EdgeGestures.Verdict.CLAIM) return "边缘带" + band
                // 全屏横滑:任意起手,横移72dp且横向两倍于纵向
                // v45 s57:旧行 return 被写进注释,全屏横滑永不成立,只剩长按才触发的错觉
                if (ax >= 72f && ax >= 1.6f * ay) return if (dx > 0) "全屏左→右" else "全屏右→左"
                // v31用户定:下滑不用,只留左→右/右→左/下→上三向
                // v32收窄:底部160dp区太宽,正常上滑看内容误触发退出
                // (用户20:15反馈)。只认最底部边缘40dp内起手(导航行/
                // 输入框一带,正常滚动不在这起手)+上移64dp+纵向2.2倍。
                // s265 底部上滑已在 editableFocused 让行前判定
                return null
            }
            when (e.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY; downAt = e.eventTime; state = 0
                    previewingWeb = false
                    longHeld = false
                    SendQueue.onWebTouched()
                    RunLog.i("按钮", "网页触摸 DOWN (" + xDp.toInt() + "," + yDp.toInt() +
                        ")dp 屏宽=" + widthDp.toInt() + "dp")
                    false
                }
                android.view.MotionEvent.ACTION_POINTER_DOWN -> { state = 2; false }
                android.view.MotionEvent.ACTION_MOVE -> {
                    // 长按选字起手：按住 >450ms 还没挪出 12dp，这串是
                    // 选字不是滑退，之后拖多远都不许判退出
                    if (state == 0 && !longHeld && e.eventTime - downAt > 450 &&
                        kotlin.math.abs(e.rawX - downX) / d < 12f &&
                        kotlin.math.abs(e.rawY - downY) / d < 12f) {
                        longHeld = true; state = 2
                        RunLog.i("按钮", "网页长按选字起手，滑退判定让行")
                    }
                    if (state == 3) {
                        val dx = (e.rawX - downX) / d; val dy = (e.rawY - downY) / d
                        predictiveProgress(predDirLocal,
                            if (predDirLocal == 0) -dy else
                                if (predDirLocal > 0) dx else -dx)
                        true
                    } else if (state != 0) state == 1
                    else {
                        val dx = (e.rawX - downX) / d; val dy = (e.rawY - downY) / d
                        val why = judgeAll(dx, dy)
                        if (why != null) claim(why, dx, dy) else {
                            // v50:边缘带内朝里18dp只跟手预览,不接管触摸串;
                            // 32dp认领后才锁定,滑回预览取消回弹
                            val bandP = EdgeGestures.bandOf(downX / d, widthDp)
                            val inwardP = when (bandP) {
                                EdgeGestures.Swipe.LEFT_IN -> dx
                                EdgeGestures.Swipe.RIGHT_IN -> -dx
                                else -> 0f
                            }
                            if (bandP != null && inwardP >= EdgeGestures.PREVIEW_DP &&
                                kotlin.math.abs(dx) > kotlin.math.abs(dy) &&
                                !selectionActive && !editableFocused) {
                                previewingWeb = true
                                predictiveProgress(
                                    if (bandP == EdgeGestures.Swipe.LEFT_IN) 1 else -1, inwardP)
                            } else if (previewingWeb && inwardP < EdgeGestures.PREVIEW_DP) {
                                previewingWeb = false; predictiveCancel()
                            }
                            false
                        }
                    }
                }
                android.view.MotionEvent.ACTION_UP -> {
                    val dx = (e.rawX - downX) / d; val dy = (e.rawY - downY) / d
                    // 点按落点：先把触摸焦点真给 WebView；页面已报编辑
                    // 框聚焦就补一记 showSoftInput（Android 官方键盘
                    // 可见性文档：窗已聚焦+View requestFocus 后显式调）
                    if (state == 0 && kotlin.math.abs(dx) < 12f &&
                        kotlin.math.abs(dy) < 12f && e.eventTime - downAt < 500) {
                        try { wv.requestFocus() } catch (ignored: Exception) {}
                        if (editableFocused) showKeyboard(wv, "点按编辑框")
                    }
                    if (state == 3) {
                        val inward = if (predDirLocal == 0) -dy else
                            if (predDirLocal > 0) dx else -dx
                        val dt = maxOf(1L, e.eventTime - downAt)
                        val vel = inward * 1000f / dt
                        if (PredictiveBack.commit(inward, vel))
                            predictiveCommit("网页跟手 inward=" + inward.toInt() +
                                "dp vel=" + vel.toInt())
                        else { RunLog.i("按钮", "预测返回取消回弹 inward=" +
                            inward.toInt() + "dp"); predictiveCancel() }
                        state = 0; return@setOnTouchListener true
                    }
                    if (state == 0) {
                        val why = judgeAll(dx, dy)
                        if (why != null) {
                            // v50 抬手补判:认领≠提交,过72dp/甩速700才退
                            claim(why + "·抬手补判", dx, dy)
                            val inward = if (predDirLocal == 0) -dy else
                                if (predDirLocal > 0) dx else -dx
                            val vel = inward * 1000f / maxOf(1L, e.eventTime - downAt)
                            if (PredictiveBack.commit(inward, vel))
                                predictiveCommit(why + "·抬手补判")
                            else predictiveCancel()
                            state = 0
                            return@setOnTouchListener true
                        } else if (previewingWeb) {
                            previewingWeb = false; predictiveCancel() // 预览滑回/未过线回弹
                        }
                    }
                    if (state != 1 && (kotlin.math.abs(dx) > 24f || kotlin.math.abs(dy) > 24f))
                        RunLog.i("按钮", "网页触摸 UP 未成立 起手=(" + (downX / d).toInt() +
                            "," + (downY / d).toInt() + ")dp 位移=(" + dx.toInt() + "," +
                            dy.toInt() + ")dp 时长=" + (e.eventTime - downAt) + "ms")
                    val was = state == 1; state = 0; was
                }
                android.view.MotionEvent.ACTION_CANCEL -> {
                    if (state == 3 || previewingWeb) predictiveCancel() // 系统抢走=取消回弹
                    previewingWeb = false
                    RunLog.i("按钮", "网页触摸 CANCEL (" + xDp.toInt() + "," + yDp.toInt() +
                        ")dp（系统抢走）")
                    state = 0; false
                }
                else -> state == 1
            }
        }
    }
    /** 长按对话卡:常驻WebView不换父容器(换父崩进程连岛一起关),
     *  只把悬浮窗从屏外移到屏幕下部显示,通话页本体立刻可见。 */
    fun borrowInto(parent: android.widget.FrameLayout): Boolean {
        cardWanted = true
        if (!healthy) {
            // 死页/加载中不上屏:会话的原生深色加载页顶着,恢复后markHealthy自动把卡推上来
            Log.i(TAG, "card wanted but page " + healthReason + ", native loading instead")
            return false
        }
        return showCardNow()
    }

    private fun showCardNow(): Boolean {
        if (borrowed) return true
        val wv = web ?: return false
        return try {
            layoutCard()
            try { wv.onResume(); wv.resumeTimers(); wv.requestFocus() } catch (ignored: Exception) {}
            // 窗焦点转移是异步的，晚一拍再 requestFocus 一次并装选字探针
            main.postDelayed({
                if (borrowed) try {
                    wv.requestFocus()
                    wv.evaluateJavascript(SELECTION_JS, null)
                    RunLog.i("网页", "网页窗焦点 窗=" + wv.hasWindowFocus() +
                        " View=" + wv.isFocused)
                } catch (ignored: Exception) {}
            }, 180)
            borrowed = true
            try { wv.evaluateJavascript("window.__nlCardVis=1", null) } catch (ignored: Exception) {}
            // 滚底等出帧确认后再滚:旧版露出后 180ms 盲滚,页面没渲回来时
            // 滚的是骨架的几何。revealWeb 的阶梯确认完会调 onWebRevealed
            probeCallWindow()
            Log.i(TAG, "webview shown as session card bottomInset=" + webBottomInsetPx); true
        } catch (e: Exception) { Log.w(TAG, "show card failed", e); false }
    }
    /** 关闭对话:悬浮窗移回屏外常驻,岛/进程不受影响。 */
    fun returnToOverlay() {
        cardWanted = false
        hideCardToOffscreen()
    }

    private fun hideCardToOffscreen() {
        hideHint()
        if (!borrowed) return
        val wv = web ?: return
        try {
            val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val d = ctx.resources.displayMetrics.density
            // 屏外保持卡片原尺寸（十四问集成）：改回 412x800 回来要 reflow，
            // 选文件回来的滚动位置可能挪。INVISIBLE 不出帧，大一点不花钱
            val w = if (cardW > 0) cardW else (412 * d).toInt()
            // s153:窗高=子视图高+内缩,子视图 margin 不动,页面视口不变不 reflow
            val h = if (cardH > 0) cardH else (800 * d).toInt()
            val p = WindowManager.LayoutParams(w, h,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT)
            p.gravity = Gravity.TOP or Gravity.START; p.x = -w - 4; p.y = 0; p.alpha = 0.01f // 全屏外,连2px边都不留,免得敏感页判部分遮挡
            wv.alpha = 0.01f; webRoot?.alpha = 0.01f
            // 屏外就 INVISIBLE，通话不通话都一样（十四问卡顿）。旧写法没通话
            // 时恢复屏外可见，等于常年给一块没人看的 412x800 页面出帧，官网
            // 的 CSS 动画和 canvas 全在抢核。Chromium 里 View 可见性不影响
            // 探针后来量实了：hidden 时官网不渲染、定时器钳 1Hz。所以发送
            // 走屏外唤醒租约（wakeOffscreen），空闲时才 INVISIBLE 省帧。
            // 发送租约还活着就保持点亮:位置已经回屏外了,可见性等租约到期
            wv.visibility = if (System.currentTimeMillis() < effectiveWakeUntil())
                View.VISIBLE else View.INVISIBLE
            try { wv.onResume(); wv.resumeTimers() } catch (ignored: Exception) {}
            webRoot?.let { wm.updateViewLayout(it, p) }; borrowed = false
            onWebImeInset?.invoke(0) // v45:网页键盘高度清零
            editableFocused = false; selectionActive = false
            try { wv.evaluateJavascript("window.__nlCardVis=0", null) } catch (ignored: Exception) {}
            Log.i(TAG, "webview back offscreen, island untouched")
        } catch (e: Exception) { Log.w(TAG, "hide card failed", e) }
    }

    fun reload() {
        // 登录页 onPageFinished 和导入账号都会调这个：通话中打开登录页，
        // 旧写法会把常驻页面连通话一起重载掉
        main.post {
            if (FocusNotif.inCallNow || callActive())
                RunLog.w("网页", "通话在进行，常驻页面不重载（登录态下次空闲再同步）")
            else wakeOffscreen("登录态同步", { _ ->
                if (!FocusNotif.inCallNow && !callActive()) web?.loadUrl(HOME)
            }, protectedMs = 60_000)
        }
    }

    // ---- 长按页原生模式(2026-12-21):WebView 藏后台通话,露出是降级开关 ----
    /** 原生页在前:确保 WebView 屏外+INVISIBLE,但绝不 onPause,通话照常。 */
    /** v36:边缘带点按转发。raw 坐标换算到网页窗内(顶沿公式同 layoutCard),
     *  合成 DOWN+UP 派给 WebView,图标在带里也能按;滑退成立时不走这条。 */
    /** 编辑框真聚焦时把键盘叫出来。只在网页露出时调，不抢别的 App。 */
    private fun showKeyboard(wv: WebView, why: String) {
        main.postDelayed({
            if (!borrowed || !editableFocused) return@postDelayed
            try {
                wv.requestFocus()
                val imm = ctx.getSystemService(Context.INPUT_METHOD_SERVICE)
                    as android.view.inputmethod.InputMethodManager
                val ok = imm.showSoftInput(wv,
                    android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
                RunLog.i("网页", "叫键盘 " + why + " showSoftInput=" + ok +
                    " 窗焦点=" + wv.hasWindowFocus() + " View焦点=" + wv.isFocused)
            } catch (e: Exception) { RunLog.w("网页", "叫键盘失败:" + e.message) }
        }, 120)
    }

    /** 边缘带长按选字的整串转发（坐标换算同 tapAt）。 */
    fun tapStream(action: Int, rawX: Float, rawY: Float) {
        main.post {
            val wv = web ?: return@post
            if (!borrowed) return@post
            val y = rawY - webTopPx()
            if (y < 0) return@post
            val now = android.os.SystemClock.uptimeMillis()
            try {
                val ev = android.view.MotionEvent.obtain(now, now, action, rawX, y, 0)
                wv.dispatchTouchEvent(ev); ev.recycle()
            } catch (ignored: Exception) {}
        }
    }

    fun tapAt(rawX: Float, rawY: Float) {
        main.post {
            val wv = web ?: return@post
            if (!borrowed) return@post
            val x = rawX; val y = rawY - webTopPx()
            if (y < 0) return@post
            val now = android.os.SystemClock.uptimeMillis()
            try {
                val d = android.view.MotionEvent.obtain(now, now,
                    android.view.MotionEvent.ACTION_DOWN, x, y, 0)
                wv.dispatchTouchEvent(d); d.recycle()
                val u = android.view.MotionEvent.obtain(now, now + 60,
                    android.view.MotionEvent.ACTION_UP, x, y, 0)
                wv.dispatchTouchEvent(u); u.recycle()
            } catch (ignored: Exception) {}
        }
    }

    fun hideForNative() {
        main.post {
            cardWanted = false
            if (borrowed) hideCardToOffscreen()
            val wv = web ?: return@post
            if (System.currentTimeMillis() >= effectiveWakeUntil()) wv.visibility = View.INVISIBLE
            try { wv.onResume(); wv.resumeTimers() } catch (ignored: Exception) {}
            try { wv.evaluateJavascript("window.__nlCardVis=0", null) } catch (ignored: Exception) {}
            Log.i(TAG, "webview INVISIBLE behind native page, timers resumed, inCall=" +
                FocusNotif.inCallNow)
        }
    }

    // ---- 屏外唤醒(第3段) ----
    // 探针实测:屏外 INVISIBLE 时 12/12 份 vis=hidden,官网自己不渲染
    // (DOM 401-557 个元素,露出来立刻 1167+),定时器没真音频时钳到 1Hz。
    // 旧注释「View 可见性不影响页面可见性」被推翻了。唤醒的形状:窗一
    // 毫米不动(还是全屏外、不可触、不可聚焦,敏感页遮挡那条红线不碰),
    // 只把 View 点亮成 VISIBLE 并 onResume/resumeTimers。Chromium 的页面
    // 可见性认 View 和窗口的可见性,不认位置——这句在真机验之前是推断,
    // 所以每次唤醒都把 visibilityState 前后和消息条数记进日志,认不认
    // 一跑就知道。不重载、不动音频、不抢焦点,通话照常。租约到期或队列
    // 说处理完了,轮询把它退回 INVISIBLE,不常年给没人看的页面出帧。
    @Volatile private var wakeUntil = 0L        // 发送队列那份,收工能缩
    @Volatile private var callWakeUntil = 0L    // 拨号/重载/重建那份,受保护
    @Volatile private var wakeWhy = ""

    private fun effectiveWakeUntil(): Long = maxOf(wakeUntil, callWakeUntil)

    /** 受保护租约:拨号中握到预算结束再多 15 秒渲染,空闲重载给 60 秒。 */
    private fun callWakeMs(): Long =
        if (callActive() && callStartedAt > 0)
            (callStartedAt + CALL_BUDGET_MS + 15_000 - System.currentTimeMillis())
                .coerceIn(30_000, CALL_BUDGET_MS + 15_000)
        else 60_000

    private fun grantWake(why: String, protectedMs: Long) {
        val until = System.currentTimeMillis() + protectedMs
        if (until > callWakeUntil) callWakeUntil = until
        wakeWhy = why
    }

    /** 拨号结束了(接通/失败/取消):受保护租约收成 6 秒,轮询退回省帧。
     *  发送队列自己的租约不动,它有活儿页面照样醒着。 */
    private fun releaseCallWake() {
        val cap = System.currentTimeMillis() + 6_000
        if (callWakeUntil > cap) callWakeUntil = cap
    }

    /**
     * 通话心跳判定（第 6 问）。本地 inCallNow 只认挂断钮缓存，官方
     * 22:47 挂了它说到 22:54，岛、长按页、计时全跟着说谎。现在每轮
     * 轮询拿 pc 连接状态、麦轨、电平包龄审它：硬证据连续两轮判死，
     * 软证据只点亮复查，一通真电话不许被安静掐掉。
     */
    private fun judgeHeartbeat(o: JSONObject, domInCall: Boolean) {
        val hb = o.optJSONObject("hb") ?: return
        val now = System.currentTimeMillis()
        fun arr(k: String): List<String> {
            val a = hb.optJSONArray(k) ?: return emptyList()
            return (0 until a.length()).map { a.optString(it) }
        }
        val pcs = arr("pcs"); val mic = arr("mic")
        val pcStates = pcs.map { it.substringBefore('/') }
        val micTracks = mic.map { it.substringBefore('/') }
        val levelAge = if (AudioLevels.lastAt > 0) now - AudioLevels.lastAt else -1L
        lastPcStates = pcStates; lastMicTracks = micTracks; lastLevelAgeMs = levelAge
        if (pcStates.any { it == "connected" || it == "connecting" ||
                it == "checking" || it == "disconnected" } ||
            micTracks.any { it == "live" } ||
            (levelAge in 0..CallLiveness.LEVEL_STALE_MS)) lastPcLiveAt = now
        // s277 连接宽限：拨号中/显式意图刚接通给 pc 建连时间；
        // 进程刚起 20 秒内无显式意图的 inCall 是重启恢复的陈旧 UI，
        // 不给宽限，空证据两轮判死上闩。不信 DOM 挂断钮 alone。
        val grace = callActive() || pendingCall ||
            (inCallSince > 0 && now - inCallSince < 10_000 &&
                (explicitCallIntent || NailongPhase.callIntent ||
                    now - processStartedAt > 20_000))
        val e = CallEvidence(
            hangVisible = domInCall,
            pcStates = pcStates,
            micTracks = micTracks,
            levelAgeMs = levelAge,
            micZeroMs = if (AudioLevels.micZeroSince > 0) now - AudioLevels.micZeroSince else 0,
            holdOn = NailongPhase.holdOn, micMuted = NailongPhase.micMuted,
            connectingGrace = grace)
        val (verdict, why) = CallLiveness.judge(e)
        val line = "判=" + verdict + "(" + why + ") pc=" + pcs + " 麦轨=" + mic +
            " vis=" + hb.optString("vis") + " 电平包龄=" + e.levelAgeMs +
            "ms 麦RMS=" + String.format(java.util.Locale.US, "%.4f", AudioLevels.micRms) +
            " 下行RMS=" + String.format(java.util.Locale.US, "%.4f", AudioLevels.remoteRms)
        if ((FocusNotif.inCallNow || verdict == CallLiveness.Verdict.DEAD) &&
            line.substringBefore(" 电平包龄") != lastHeartbeatLog) {
            lastHeartbeatLog = line.substringBefore(" 电平包龄")
            RunLog.i("通话", "通话心跳 | " + line)
        }
        FocusNotif.callMicDead = FocusNotif.inCallNow &&
            (mic.isNotEmpty() && mic.none { it.startsWith("live") } ||
                (AudioLevels.zeroSince > 0 && now - AudioLevels.zeroSince > 2000 &&
                    !NailongPhase.holdOn))
        when (verdict) {
            CallLiveness.Verdict.DEAD -> {
                liveStableSince = 0L
                if (!FocusNotif.inCallNow) { hardDeadRounds = 0; return }
                hardDeadRounds++
                if (hardDeadRounds >= CallLiveness.HARD_ROUNDS) {
                    hardDeadRounds = 0
                    declareZombieDead(why)
                }
            }
            CallLiveness.Verdict.SUSPECT -> {
                hardDeadRounds = 0
                if (FocusNotif.inCallNow && !borrowed)
                    wakeOffscreen("心跳可疑复查", { lit ->
                        if (lit.isNotEmpty()) RunLog.i("通话", "心跳可疑(" + why + "),点亮复查 | " + lit.take(110))
                    }, protectedMs = 30_000)
            }
            CallLiveness.Verdict.LIVE -> {
                hardDeadRounds = 0
                // s247 假接通(inCall旗true但pc closed)走DEAD不清计数;
                // 真LIVE稳定满10秒才清,防抖动高频建连
                if (FocusNotif.inCallNow) {
                    if (liveStableSince == 0L) liveStableSince = now
                    else if (now - liveStableSince > 10_000 && zombieRedials > 0) {
                        zombieRedials = 0
                        RunLog.i("通话", "通话真稳定了,自动重拨计数清零")
                    }
                }
            }
            else -> { hardDeadRounds = 0; liveStableSince = 0L }
        }
    }

    /**
     * 判死就拉回真实状态：清通话、收通话槽、节点缓存失效重扫状态词。
     * 用户在长按页且要通话就自动重拨（守护录音先让位，别抢麦）；
     * 不在长按页只清状态，不偷偷拨号。文字能发不等于通话好了，
     * 这两件事分开验、分开修。
     */
    private fun declareZombieDead(why: String) {
        val wasShowing = NailongSession.showing
        val wantCall = NailongPhase.callIntent
        // s247 挂断优先+熔断:你亲手挂断/挂断进行中只清状态绝不重拨;
        // 连续自动重拨上限2次,假接通不清计数,超限停在已结束给出口
        val userEnded = userEndedCall || hangupInProgress
        val canRedial = WakeCallPolicy.canZombieRedial(wasShowing, explicitCallIntent, userEnded, zombieRedials) // s264 显式意图硬闸
        RunLog.w("通话", "这通电话其实早就断了(" + why + "),本地状态一直在说谎。" +
            "我清掉僵尸通话、收通话槽" +
            when {
                canRedial -> ",现在自动重拨(第" + (zombieRedials + 1) + "/2次)"
                userEnded -> ",你已挂断,不重拨"
                wasShowing && wantCall -> ",自动重拨已达上限,不再拨"
                else -> ",你下次长按我重新拨"
            })
        FocusNotif.inCallNow = false
        FocusNotif.callMicDead = false
        inCallSince = 0L
        deadLatchAt = System.currentTimeMillis(); deadLatchSuppressed = 0; deadLatchLogAt = 0L
        NailongPhase.holdOn = false; NailongPhase.micMuted = false
        try { web?.evaluateJavascript("window.__nlEls=null;window.__nlHangBtn=null;" +
            CallJs.RESET_DOWN_JS, null) } catch (ignored: Exception) {}
        SendQueue.onCallTransition(false)
        FocusNotif.officialListener?.run()   // 右边那只当场收掉
        if (canRedial) {
            zombieRedials++
            val redialDelayMs = if (zombieRedials == 1) 2000L else 5000L
            zombieNotice = "刚才那通其实早就断了，麦克风也没接上。我正在重新拨（第" +
                zombieRedials + "次），接通了能量条会跟着你的声音走。"
            // 守护录音先让位再拨:判死清状态后它可能恢复录音,别跟重拨抢麦
            try {
                val i = android.content.Intent(ctx, ShellService::class.java)
                    .setAction(ShellService.ACTION_MIC_OFF)
                if (android.os.Build.VERSION.SDK_INT >= 26)
                    ctx.startForegroundService(i) else ctx.startService(i)
            } catch (e: Exception) {}
            callStage = CallStage.IDLE; pendingCall = false; dialing = false
            val genAtQueue = callGen
            main.postDelayed({
                // s247 排队重拨执行前复查:你在这期间挂断/意图没了/页面关了就作废
                if (genAtQueue != callGen || userEndedCall || hangupInProgress ||
                    !explicitCallIntent || !NailongSession.showing) {
                    RunLog.i("通话", "排队的自动重拨作废 | 你已挂断=" + userEndedCall +
                        " 意图=" + NailongPhase.callIntent + " 页面开着=" + NailongSession.showing)
                    return@postDelayed
                }
                wakeOffscreen("僵尸通话重拨前点亮", { _ ->
                    SendQueue.flushOnWake("判死重拨")
                    startCall("僵尸通话自动重拨")
                }, protectedMs = 60_000)
            }, redialDelayMs)
        } else {
            NailongPhase.callIntent = false; explicitCallIntent = false
            try { ctx.getSharedPreferences("call_intent_persist", 0).edit()
                .putBoolean("want", false).apply() } catch (ignored: Exception) {}
            if (wasShowing && wantCall && !userEnded)
                zombieNotice = "刚才那通断了，自动重拨两次没接上，我先停了。想再通话点坞上的重新通话。"
            SendQueue.flushOnWake("判死清状态")
            // s277假通话UI还挂在网页上没输入框:4秒后页面仍不可拨且
            // 没被借走就重载逃生回文字态,队列条目落盘续发不卡死
            main.postDelayed({
                if (!FocusNotif.inCallNow && !callActive() && !borrowed && !callable()) {
                    RunLog.w("网页", "假通话清后页面仍不可拨,重载回文字态让发送直达")
                    reloadNow("fake-call-clear")
                }
            }, 4_000)
        }
    }

    /**
     * 长按唤醒的主动点亮（第 6 问）。旧流程长按时 hideForNative 把
     * 过期租约的页面设 INVISIBLE、看见僵尸 inCall 又不拨号不点亮，
     * 队列堵到他亲手开网页。现在不管本地以为在不在通话，先点亮、
     * 强制一轮轮询拿新鲜心跳、冲刷队列；靠他自己点网页激活算没修好。
     */
    fun wakeAndVerify(why: String) {
        main.post {
            grantWake("长按唤醒:" + why, 60_000)
            wakeOffscreen("长按唤醒", { lit ->
                RunLog.i("唤醒", "长按主动点亮网页(" + why + ") | " +
                    lit.ifEmpty { "已经醒着" }.take(140) +
                    " 本地通话=" + FocusNotif.inCallNow)
                // 强制一轮轮询:心跳、状态词、头像都拿新鲜的,不等节拍
                main.removeCallbacks(poll); main.post(poll)
                main.postDelayed({ SendQueue.flushOnWake(why) }, 600)
            }, protectedMs = 60_000)
        }
    }


    @Volatile private var sendLeaseActive = false
    @Volatile private var sendLeaseGen = 0        // s114租约代次:旧回调不许恢复新租约
    @Volatile private var sendLeaseOwner = ""     // 租约主人(send:<id>/clear-attach)
    /** s114发送租约露出:窗挪屏内(先alpha0.01不可触可聚焦),硬等
     *  visible+hasFocus+(composer或entry)证据(探针复用SendJs判定);
     *  900ms还hidden才降级alpha=1短暂真露出并明说,visible但没框
     *  不闪屏。所有失败/超时退出统一恢复租约;就绪才把租约交给
     *  发送流程,收工由pageWorkDone按主人恢复。等不到不盲注。 */
    private fun wakeForSend(why: String, cb: (String) -> Unit) {
        main.post {
            val wv = web; if (wv == null) { cb("send-not-ready:no-webview"); return@post }
            wakeUntil = System.currentTimeMillis() + 50_000; wakeWhy = why
            val gen = ++sendLeaseGen
            val t0 = System.currentTimeMillis(); var done = false; var focusRequested = false
            fun finish(msg: String, restore: Boolean) {
                if (!done) { done = true; if (restore) restoreSendLease(gen, why); cb(msg) }
            }
            // 探针回调永不回来(页面主线程卡死)也要退出并恢复,不留全alpha窗抢焦点
            main.postDelayed({
                if (!done) { RunLog.w("发送", "发送租约探针4秒没回话,恢复租约不盲注")
                    finish("send-not-ready:probe-timeout", restore = true) }
            }, 4000)
            fun probe(stage: String, n: Int) {
                if (done) return
                wv.evaluateJavascript(SendJs.LEASE_PROBE_JS) { v ->
                    if (!done) {
                    val r = jsString(v)
                    when {
                        r.startsWith("visible") && r.contains("focus=true") &&
                            (r.contains("composer=yes") || r.contains("entry=yes")) ->
                            finish("send-ready " + stage + " " + r + " 用了" +
                                (System.currentTimeMillis() - t0) + "ms", restore = false)
                        System.currentTimeMillis() - t0 > 3500 -> {
                            RunLog.w("发送", "发送租约等满3.5秒没就绪,恢复租约不盲注: " + r)
                            finish("send-not-ready:" + r, restore = true)
                        }
                        stage == "低alpha" && System.currentTimeMillis() - t0 > 900 &&
                            !borrowed && r.startsWith("hidden") && gen == sendLeaseGen -> {
                            try { val lp = webRoot?.layoutParams as WindowManager.LayoutParams
                                lp.alpha = 1f; wv.alpha = 1f; webRoot?.alpha = 1f
                                (ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager)
                                    .updateViewLayout(webRoot, lp) } catch (ignored: Exception) {}
                            RunLog.w("发送", "低alpha露出仍hidden,降级短暂真露出等证据(明说,不盲注) " + r)
                            main.postDelayed({ probe("真露出", n + 1) }, 250)
                        }
                        else -> {
                            if (!borrowed && !focusRequested && r.startsWith("visible") &&
                                !r.contains("focus=true") &&
                                System.currentTimeMillis() - t0 > 900) {
                                focusRequested = true
                                try { wv.requestFocus() } catch (ignored: Exception) {}
                                RunLog.i("发送", "租约露出900ms页面还没focus,这才请求一次焦点")
                            }
                            main.postDelayed({ probe(stage, n + 1) }, 200)
                        }
                    }
                    }
                }
            }
            if (borrowed) { probe("网页在场", 0); return@post }
            try {
                val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                val dm = ctx.resources.displayMetrics
                val w = if (cardW > 0) cardW else dm.widthPixels
                val h = if (cardH > 0) cardH else (800 * dm.density).toInt()
                val lp = WindowManager.LayoutParams(w, h,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT)
                lp.gravity = Gravity.TOP or Gravity.START
                lp.x = webSafeLeftPx; lp.y = (92 * dm.density).toInt(); lp.alpha = 0.01f
                wv.alpha = 0.01f; webRoot?.alpha = 0.01f; wv.visibility = View.VISIBLE
                webRoot?.let { wm.updateViewLayout(it, lp) }; sendLeaseActive = true; sendLeaseOwner = why
                try { wv.onResume(); wv.resumeTimers() } catch (ignored: Exception) {}
                // s12租约露出不抢焦点:先等窗自己拿到focus,900ms还没有才请求一次
                RunLog.i("发送", "发送租约露出(屏内低alpha不可触) why=" + why + " gen=" + gen)
            } catch (e: Exception) {
                // 露出半路抛错也可能已挪窗:按本代租约统一恢复再回报
                sendLeaseActive = true; sendLeaseOwner = why
                finish("send-not-ready:lease-" + e.message, restore = true); return@post }
            main.postDelayed({ probe("低alpha", 0) }, 150)
        }
    }
    fun sendLeaseActiveNow(): Boolean = sendLeaseActive // s12会话布局冻结判定

    /** 统一恢复:代次/主人对不上说明是旧流程收工,不许动新租约的窗。 */
    private fun restoreSendLease(gen: Int? = null, why: String = "") {
        if (gen != null && gen != sendLeaseGen) {
            RunLog.i("发送", "旧代租约恢复跳过 gen=" + gen + " 现=" + sendLeaseGen); return }
        val ownerId = sendLeaseOwner.substringAfter(':', "")
        val whyId = why.substringAfter(':', "")
        if (sendLeaseActive && ownerId.isNotEmpty() && whyId.isNotEmpty() && ownerId != whyId) {
            RunLog.i("发送", "租约主人对不上不恢复 owner=" + sendLeaseOwner + " why=" + why); return }
        if (!sendLeaseActive || borrowed) { sendLeaseActive = false; sendLeaseOwner = ""; return }
        sendLeaseActive = false; sendLeaseOwner = ""
        val wv = web ?: return
        try {
            val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val d = ctx.resources.displayMetrics.density
            val w = if (cardW > 0) cardW else (412 * d).toInt()
            val h = if (cardH > 0) cardH else (800 * d).toInt()
            val lp = WindowManager.LayoutParams(w, h,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT)
            lp.gravity = Gravity.TOP or Gravity.START; lp.x = -w - 4; lp.y = 0; lp.alpha = 0.01f
            wv.alpha = 0.01f; webRoot?.alpha = 0.01f
            webRoot?.let { wm.updateViewLayout(it, lp) }
            RunLog.i("发送", "发送租约退回屏外,焦点还给长按页")
        } catch (e: Exception) { RunLog.w("发送", "发送租约恢复失败:" + e.message) }
    }

    private fun wakeOffscreen(why: String, cb: (String) -> Unit, protectedMs: Long = 0) {
        main.post {
            // 租约先记账再看现场:网页在场时拨号,中途收回屏外也要保持点亮
            if (protectedMs > 0) grantWake(why, protectedMs)
            val wv = web
            if (wv == null) { cb("no-webview"); return@post }
            if (borrowed) { cb("网页在场,不用唤醒 vis=visible"); return@post }
            val already = System.currentTimeMillis() < effectiveWakeUntil() &&
                wv.visibility == View.VISIBLE
            if (protectedMs == 0L) {
                // 一次发送最长:注入 25 秒 + 等回执。租约给够,处理完会提前退
                wakeUntil = System.currentTimeMillis() + 50_000
                wakeWhy = why
            }
            if (already) { cb(""); return@post }   // 已经醒着,只续租,不刷日志
            // 探针回调可能永远不来(页面主线程卡死):2.6 秒封顶强制点亮
            // 放行,重载和拨号不许被一页死页面钉死
            var finished = false
            fun doneOnce(msg: String) { if (!finished) { finished = true; cb(msg) } }
            main.postDelayed({
                if (!finished) {
                    wv.visibility = View.VISIBLE
                    try { wv.onResume(); wv.resumeTimers() } catch (ignored: Exception) {}
                    doneOnce("探针 2.6 秒没回话,已强制点亮放行(窗没挪)")
                }
            }, 2600)
            val t0 = System.currentTimeMillis()
            fun probe(tag: String, done: (String) -> Unit) {
                try {
                    wv.evaluateJavascript(
                        "(function(){return document.visibilityState+' msgs='+" +
                        "document.querySelectorAll('[data-message-id]').length+" +
                        "' els='+document.querySelectorAll('*').length;})()") { v ->
                        done(tag + "=" + jsString(v).trim('"'))
                    }
                } catch (e: Exception) { done(tag + "=err") }
            }
            probe("前") { before ->
                wv.visibility = View.VISIBLE   // 窗还在全屏外,只是点亮
                try { wv.onResume(); wv.resumeTimers() } catch (ignored: Exception) {}
                // 等官网把 DOM 渲回来:2 秒级预算(探针坏情况),每 250ms 看一眼,
                // visible 了就走,等满了也照常发——附件认领在 hidden 下也能干,
                // 不能因为唤醒没成功就把队列钉死
                fun wait(n: Int) {
                    probe("后") { after ->
                        when {
                            after.contains("visible") && !after.contains("hidden") ->
                                doneOnce("屏外点亮 " + before + " → " + after + " 用了" +
                                    (System.currentTimeMillis() - t0) + "ms(窗没挪、没重载、通话=" +
                                    FocusNotif.inCallNow + ")")
                            n >= 8 -> doneOnce("屏外点亮等满2秒还是 " + before + " → " + after +
                                ",照常发,真机证据就这一行(窗没挪、没重载)")
                            else -> main.postDelayed({ wait(n + 1) }, 250)
                        }
                    }
                }
                main.postDelayed({ wait(1) }, 250)
            }
        }
    }

    /** 官网通话小窗和底部导航的结构探针,只记不改。没真机 DOM 证据
     *  就注入 CSS 很容易把通话层弄坏(挂断判定认可见性),先把挂断钮
     *  的祖先链和贴底的 fixed 元素矩形记进日志,下一轮照实数收。 */
    private fun probeCallWindow() {
        val wv = web ?: return
        main.postDelayed({
            try { wv.evaluateJavascript(CALL_WINDOW_PROBE_JS) { v ->
                RunLog.i("网页", "通话小窗探针 " + jsString(v).take(700))
            } } catch (ignored: Exception) {}
        }, 900)
    }

    /** 队列处理完了:租约缩到 4 秒,轮询到点把页面退回屏外 INVISIBLE。 */
    private fun shortenWake(why: String) {
        val cap = System.currentTimeMillis() + 4_000
        if (wakeUntil > cap) wakeUntil = cap
        wakeWhy = why
    }

    data class RevealResult(val ok: Boolean, val stage: String,
                            val ms: Long, val detail: String)
    private var frameReqId = 0L
    private var hintView: android.view.View? = null

    /**
     * 露出带回执（黑屏第 5 问）。旧版 main.post 异步挪窗、成没成只进
     * 一行 logcat，状态机早就记了成功；s19 整块纯黑，代码账本上这次
     * 露出是成功的。现在 postVisualStateCallback 带 800ms 超时判出帧，
     * 没出帧走阶梯，修不好盖原生提示层明说。通话中绝不重载、不用
     * onPause（音频风险离机量不了），没通话时二级才用 DuckDuckGo 式
     * onPause/onResume 逼帧一次。
     */
    fun revealWeb(why: String = "手动露出", done: (RevealResult) -> Unit = {}) {
        main.post {
            cardWanted = true
            val t0 = System.currentTimeMillis()
            val wv = web
            if (wv == null) {
                val r = RevealResult(false, "没 WebView", 0, healthReason)
                RunLog.w("网页", "露出失败 | " + r); showHint(why); done(r); return@post
            }
            if (!showCardNow() && !borrowed) {
                // 冷启动加窗失败过的话每次露出都死在这儿:先重试加窗
                if (!wv.isAttachedToWindow) {
                    try {
                        (ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager)
                            .addView(webRoot, webRoot?.layoutParams)
                        RunLog.i("网页", "网页窗当初没加上,我重新加了一次")
                    } catch (e: Exception) { RunLog.w("网页", "重新加窗没成：" + e.message) }
                }
                if (!showCardNow() && !borrowed) {
                    val r = RevealResult(false, "加窗失败", System.currentTimeMillis() - t0, healthReason)
                    RunLog.w("网页", "露出失败 | " + r); showHint(why); done(r); return@post
                }
            }
            fun finish(ok: Boolean, stage: String, detail: String) {
                val r = RevealResult(ok, stage, System.currentTimeMillis() - t0, detail)
                if (ok) {
                    lastFrameAt = System.currentTimeMillis()
                    hideHint()
                    RunLog.i("网页", "网页露出出帧确认 | 阶段=" + stage + " 用了=" + r.ms +
                        "ms " + detail + " 通话=" + FocusNotif.inCallNow)
                    SendQueue.onWebRevealed()
                } else {
                    RunLog.w("网页", "网页露出没出帧 | 死在=" + stage + " 用了=" + r.ms +
                        "ms " + detail + " 通话=" + FocusNotif.inCallNow +
                        "（提示层盖上了，不装死机）")
                    showHint(why)
                }
                done(r)
            }
            // 像素探针:无障碍截图拍合成器实像素,裁网页卡内缩2%缩放64x96
            // 算非背景占比/方差。回调只证明提交过一帧,黑帧也触发——
            // 2026-12-22 15:12 五次回调全到用户整块黑,成功必须过像素。
            fun pixelProbe(stage: String, dom: String, next: () -> Unit, retry: Boolean = true) {
                val p0 = System.currentTimeMillis()
                AssistCapture.takeFullShotCoded { bmp, code ->
                    if (bmp == null) {
                        if (code == 3 && retry) {
                            main.postDelayed({ pixelProbe(stage, dom, next, false) }, 650)
                        } else {
                            // 探针失败明说没验成,不装成功也不误判黑进阶梯
                            finish(true, stage, dom + " 像素没验成(code=" + code + ")")
                        }
                        return@takeFullShotCoded
                    }
                    try {
                        val lp = webRoot?.layoutParams as? WindowManager.LayoutParams
                        val x0 = (lp?.x ?: 0); val y0 = (lp?.y ?: 0)
                        val cw = if (cardW > 0) cardW else bmp.width
                        val ch = if (cardH > 0) cardH else bmp.height
                        val ix = (cw * 0.02).toInt(); val iy = (ch * 0.02).toInt()
                        val rx = (x0 + ix).coerceIn(0, bmp.width - 1)
                        val ry = (y0 + iy).coerceIn(0, bmp.height - 1)
                        val rw = (cw - 2 * ix).coerceIn(1, bmp.width - rx)
                        val rh = (ch - 2 * iy).coerceIn(1, bmp.height - ry)
                        val crop = Bitmap.createBitmap(bmp, rx, ry, rw, rh)
                        val small = Bitmap.createScaledBitmap(crop, 64, 96, true)
                        val px = IntArray(64 * 96)
                        small.getPixels(px, 0, 64, 0, 0, 64, 96)
                        if (small !== crop) small.recycle()
                        crop.recycle()
                        val st = FrameProbePolicy.analyze(px)
                        val detail = dom + " " + st.describe() +
                            " 探针耗时=" + (System.currentTimeMillis() - p0) + "ms"
                        if (st.black) {
                            RunLog.w("网页", "像素判黑 阶段=" + stage + " " + detail)
                            next()
                        } else finish(true, stage, detail)
                    } catch (e: Exception) {
                        finish(true, stage, dom + " 像素没验成(" + e.message + ")")
                    } finally { try { bmp.recycle() } catch (ignored: Exception) {} }
                }
            }
            fun awaitFrame(stage: String, next: () -> Unit) {
                var settled = false
                val id = ++frameReqId
                fun probeDom(timedOut: Boolean) {
                    wv.evaluateJavascript(
                        "(function(){return document.visibilityState+' msgs='+" +
                        "document.querySelectorAll('[data-message-id]').length+" +
                        "' els='+document.querySelectorAll('*').length;})()") { v ->
                        val d = jsString(v).trim('"') + if (timedOut) " 回调超时" else ""
                        val els = Regex("els=(\\d+)").find(d)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                        if (els in 1..300 && !FocusNotif.inCallNow)
                            finish(false, "出帧了但 DOM 是骨架", d)
                        else pixelProbe(stage, d, next)
                    }
                }
                main.postDelayed({ if (!settled) { settled = true; probeDom(true) } }, 800)
                try {
                    wv.postVisualStateCallback(id, object : WebView.VisualStateCallback() {
                        override fun onComplete(req: Long) {
                            if (settled) return
                            settled = true
                            probeDom(false)
                        }
                    })
                } catch (e: Exception) { if (!settled) { settled = true; probeDom(true) } }
            }
            // 真边沿:窗高-1px跨一帧再恢复,给Chromium尺寸对账信号。
            // 同帧连发会被合并成一次relayout等于没发(旧alpha阶梯的病)。
            fun heightEdge(then: () -> Unit) {
                // s153:尺寸边沿改子视图 margin,不改窗高(改窗顶键盘)
                try {
                    val lp = wv.layoutParams as? android.widget.FrameLayout.LayoutParams
                    if (lp == null || cardH <= 0) { then(); return }
                    lp.bottomMargin = webBottomInsetPx + 1; wv.layoutParams = lp
                    wv.postOnAnimation {
                        try {
                            lp.bottomMargin = webBottomInsetPx; wv.layoutParams = lp
                            wv.onResume(); wv.resumeTimers(); wv.requestLayout()
                            wv.postInvalidateOnAnimation()
                        } catch (ignored: Exception) {}
                        then()
                    }
                } catch (e: Exception) { RunLog.w("网页", "高度边沿出错：" + e.message); then() }
            }
            // 恢复阶梯（v23 五板斧增量）：每级后 awaitFrame+像素复验，
            // 黑了下一级。wiggle 有 DDG 方法体背书；可见性/尺寸/GONE
            // 自研垫后；摘窗只给非通话（无榜样、通话中禁用）；layer
            // 切换无 WebView 榜样，不做。通话中不重载、不用 onPause。
            fun stageWiggle(then: () -> Unit) {
                // DDG wiggle 形状：延迟 100ms、shown 复查、滚动抖 1px
                main.postDelayed({
                    try {
                        if (wv.isShown) { wv.scrollBy(0, 1); wv.scrollBy(0, -1) }
                        wv.onResume(); wv.resumeTimers(); wv.invalidate()
                    } catch (ignored: Exception) {}
                    then()
                }, 100)
            }
            fun stageVisibility(then: () -> Unit) {
                try {
                    wv.visibility = View.INVISIBLE
                    wv.postOnAnimation {
                        wv.visibility = View.VISIBLE
                        if (!FocusNotif.inCallNow && !callActive()) {
                            try { wv.onPause(); wv.onResume() } catch (ignored: Exception) {}
                            RunLog.i("网页", "黑屏阶梯:没通话,用了一次 onPause/onResume 逼帧")
                        }
                        heightEdge(then)
                    }
                } catch (e: Exception) {
                    RunLog.w("网页", "阶梯可见性翻转出错：" + e.message); then()
                }
            }
            fun stageBigResize(then: () -> Unit) {
                // s153:大尺寸边沿改子视图 margin,不改窗高
                try {
                    val lp = wv.layoutParams as? android.widget.FrameLayout.LayoutParams
                    if (lp == null || cardH <= 0) { then(); return }
                    lp.bottomMargin = webBottomInsetPx + cardH / 3; wv.layoutParams = lp
                    main.postDelayed({
                        try {
                            lp.bottomMargin = webBottomInsetPx; wv.layoutParams = lp
                            wv.onResume(); wv.resumeTimers(); wv.requestLayout()
                            wv.postInvalidateOnAnimation()
                        } catch (ignored: Exception) {}
                        then()
                    }, 150)
                } catch (e: Exception) {
                    RunLog.w("网页", "阶梯大尺寸边沿出错：" + e.message); then()
                }
            }
            fun stageGone(then: () -> Unit) {
                try {
                    wv.visibility = View.GONE
                    // GONE 时 postOnAnimation 不保证跑，用定时跨帧
                    main.postDelayed({
                        wv.visibility = View.VISIBLE
                        try { wv.onResume(); wv.resumeTimers() } catch (ignored: Exception) {}
                        heightEdge(then)
                    }, 150)
                } catch (e: Exception) {
                    RunLog.w("网页", "阶梯 GONE 翻转出错：" + e.message)
                    try { wv.visibility = View.VISIBLE } catch (ignored: Exception) {}
                    then()
                }
            }
            fun stageReattach(then: () -> Unit) {
                // 摘窗重加：surface/ViewRootImpl 真重建。只非通话走到这。
                try {
                    val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                    val lp = webRoot?.layoutParams as? WindowManager.LayoutParams
                    if (lp == null) { then(); return }
                    wm.removeView(webRoot)
                    RunLog.i("网页", "黑屏阶梯:摘窗了,150ms 后重加(非通话)")
                    main.postDelayed({
                        var ok = false
                        for (attempt in 1..2) {
                            try { wm.addView(webRoot, lp); ok = true; break }
                            catch (e: Exception) {
                                RunLog.w("网页", "摘窗重加第" + attempt + "次失败：" + e.message)
                            }
                        }
                        if (!ok) {
                            finish(false, "摘窗重加失败", "网页窗没加回来,提示层盖上")
                            return@postDelayed
                        }
                        wv.visibility = View.VISIBLE
                        try {
                            wv.onResume(); wv.resumeTimers(); wv.requestFocus()
                            wv.requestLayout(); wv.postInvalidateOnAnimation()
                        } catch (ignored: Exception) {}
                        then()
                    }, 150)
                } catch (e: Exception) {
                    RunLog.w("网页", "阶梯摘窗出错：" + e.message); then()
                }
            }
            val stages: List<Pair<String, (() -> Unit) -> Unit>> = listOf(
                "一级 wiggle 后出帧" to ::stageWiggle,
                "二级可见性翻转后出帧" to ::stageVisibility,
                "三级大尺寸边沿后出帧" to ::stageBigResize,
                "四级 GONE 翻转后出帧" to ::stageGone,
                "五级摘窗重加后出帧" to ::stageReattach
            )
            fun runStage(idx: Int) {
                if (idx >= stages.size) {
                    finish(false, "窗上屏没出帧",
                        "阶梯走完" + if (FocusNotif.inCallNow)
                            "(通话中没用 onPause、没摘窗、没重载)" else "")
                    return
                }
                val (name, action) = stages[idx]
                if (idx == stages.lastIndex && (FocusNotif.inCallNow || callActive())) {
                    RunLog.i("网页", "黑屏阶梯:通话中跳过摘窗重加,直接盖提示层")
                    runStage(idx + 1); return
                }
                RunLog.i("网页", "黑屏阶梯进 " + name + " 通话=" + FocusNotif.inCallNow)
                action { awaitFrame(name) { runStage(idx + 1) } }
            }
            try { wv.onResume(); wv.resumeTimers(); wv.requestLayout()
                wv.postInvalidateOnAnimation() } catch (ignored: Exception) {}
            // 预防性边沿:露出原本对Chromium静默(屏外已VISIBLE去重、
            // 尺寸不变、没attach),先制造尺寸边沿再验帧
            heightEdge {
                awaitFrame("直接出帧") { runStage(0) }
            }
        }
    }

    /**
     * 黑屏原生提示层。s19 最难受的不是黑,是黑得像死机。数字按苹果
     * 设计:正文 17sp、说明 15sp 次级灰(深底约 7:1)、重试钮 44dp。
     * 悬浮窗压在网页上,放会话里会被黑窗盖住。
     */
    private fun showHint(why: String) {
        // 早退不许静默(v22 提示层截图看不见,日志里查不到它到底加没加)
        val stale = hintView
        if (stale != null && stale.isAttachedToWindow) {
            RunLog.i("网页", "提示层已经在场,不重复盖 why=" + why); return
        }
        if (stale != null) {
            RunLog.w("网页", "提示层引用还在但窗没了,撤掉重盖 why=" + why)
            hintView = null
            try { (ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager)
                .removeView(stale) } catch (ignored: Exception) {}
        }
        if (!borrowed) {
            RunLog.w("网页", "提示层没盖:网页不在场 borrowed=false why=" + why); return
        }
        val d = ctx.resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()
        val inCall = FocusNotif.inCallNow
        val box = android.widget.LinearLayout(ctx).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            // 底色与网页底拉开一档,截图里分得清是提示层不是黑帧
            setBackgroundColor(0xFF1C1C22.toInt())
            setPadding(dp(32), dp(32), dp(32), dp(32))
        }
        box.addView(android.widget.TextView(ctx).apply {
            text = "官网页面没渲出来"; textSize = 17f
            setTextColor(0xFFFFFFFF.toInt()); gravity = Gravity.CENTER
        })
        box.addView(android.widget.TextView(ctx).apply {
            text = if (inCall) "通话还连着，我没重载它。点重试，或者先回长按页说话。"
                else "我试了几级恢复还是黑的。点重试，或者先回长按页。"
            textSize = 15f; setTextColor(0xB3EBEBF5.toInt()); gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(16))
        })
        box.addView(android.widget.TextView(ctx).apply {
            text = "重试"; textSize = 17f; gravity = Gravity.CENTER
            setTextColor(0xFF101014.toInt())
            contentDescription = "重试露出官网页面"
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(NailongColors.YELLOW); cornerRadius = dp(22).toFloat()
            }
            setPadding(dp(20), 0, dp(20), 0)
            isClickable = true
            setOnClickListener { hideHint(); revealWeb("你点了黑屏重试") {} }
        }, android.widget.LinearLayout.LayoutParams(
            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, dp(44)))
        val lp = WindowManager.LayoutParams(
            if (cardW > 0) cardW else WindowManager.LayoutParams.MATCH_PARENT,
            if (cardH > 0) cardH else WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT)
        lp.gravity = Gravity.TOP or Gravity.START
        lp.alpha = 1f
        (webRoot?.layoutParams as? WindowManager.LayoutParams)?.let { lp.x = it.x; lp.y = it.y }
        try {
            (ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager).addView(box, lp)
            hintView = box
            // 同类型后加者在上:提示层在网页窗之上、会话窗之下,靠会话
            // 窗底中间透明露出。日志记实数,下次截图对不上能查
            box.post {
                RunLog.i("网页", "提示层盖上了 why=" + why + " 几何=" + lp.x + "," + lp.y +
                    " " + lp.width + "x" + lp.height + " alpha=" + lp.alpha +
                    " attached=" + box.isAttachedToWindow +
                    " shown=" + box.isShown)
            }
        } catch (e: Exception) { RunLog.w("网页", "提示层没盖上：" + e.message) }
    }

    private fun hideHint() {
        val v = hintView ?: return
        hintView = null
        try { (ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager).removeView(v) }
        catch (ignored: Exception) {}
    }

    fun webRevealed(): Boolean = borrowed

    /**
     * 暂停听/静音：麦轨验活后开关，下行动播放链增益（见 CallJs.controlJs）。
     * 目标值显式传进来，不现读 NailongPhase——连点两下时旧回调迟到，
     * 读到的已经是新状态，会把对错记到别人头上。结果只认 ok=1。
     */
    @Volatile private var micYieldState: Boolean? = null
    /**
     * s277 麦恢复只认显式意图+真连接：假 inCallNow（陈旧 DOM 挂断钮）
     * 单独不放行。真连接证据=pc connected/connecting/checking/
     * disconnected、活麦轨、近期电平、近期真连接宽限（ICE 重启空窗）；
     * 拨号中显式意图在也放行。网页亲手拨的通话靠 pc 证据放行。
     */
    private fun callLiveForMic(): Boolean {
        if (callActive() && explicitCallIntent) return true
        val now = System.currentTimeMillis()
        val pcLive = lastPcStates.any { it == "connected" || it == "connecting" ||
                it == "checking" || it == "disconnected" } ||
            lastMicTracks.any { it == "live" } ||
            lastLevelAgeMs in 0..CallLiveness.LEVEL_STALE_MS ||
            (lastPcLiveAt > 0 && now - lastPcLiveAt < 10_000)
        return pcLive && (FocusNotif.inCallNow || explicitCallIntent ||
            NailongPhase.callIntent)
    }

    /** 面板/键盘共用的有效通话：本地说在通话且有真连接证据才算。 */
    fun hasLiveCallForUi(): Boolean = callLiveForMic() || callActive()

    /**
     * 键盘起落让麦（s276 修 23:24 无通话造麦）：
     * - 让行（keyboardUp=true）：每次都真停全部页面音轨，不去重——
     *   轨可能在让行后被重新造出，去重早退会把轨留下静音输入法。
     * - 接回（keyboardUp=false）：只在真通话/拨号意图时 getUserMedia；
     *   无通话绝不造麦，改为停残留轨+清让行旗+复位音频模式。
     */
    fun micYieldForKeyboard(keyboardUp: Boolean) {
        if (!keyboardUp && !callLiveForMic()) {
            releasePageMicIfNoCall("键盘落下无通话")
            return
        }
        // 接回同态去重防反复gUM；让行不去重，每次真停并校验
        if (!keyboardUp && micYieldState == false) return
        micYieldState = keyboardUp
        main.post {
            val wv = web ?: return@post
            fun once(n: Int) {
                wv.evaluateJavascript(
                    CallJs.micYieldJs(keyboardUp, NailongPhase.holdOn, NailongPhase.micMuted)) { v ->
                    val r = jsString(v)
                    RunLog.i("键盘", "页面麦" + (if (keyboardUp) "让给输入法" else "接回") +
                        " 结果 " + r.take(200) + " 通话=" + FocusNotif.inCallNow)
                    if (!r.contains("ok=1") && n < 2) main.postDelayed({ once(n + 1) }, 600)
                    else if (!r.contains("ok=1"))
                        RunLog.w("键盘", "页面麦让行/接回三次没成,明说不装: " + r.take(200))
                    if (keyboardUp && r.contains("ok=1")) releaseAudioChannel("让麦后放声道")
                }
            }
            once(0)
        }
    }

    /**
     * s276 无通话释放页面麦：面板隐藏/键盘落下/通话结束收尾/模式
     * 看门狗共用。真通话直接返回不误停；无通话停全部音轨、清让行
     * 旗、音频模式复位 MODE_NORMAL，音量键归媒体/扬声器。
     */
    fun releasePageMicIfNoCall(why: String) {
        if (callLiveForMic()) {
            RunLog.i("通话", "释放页面麦被拦(" + why + ")：真通话/拨号中，不误停")
            return
        }
        micYieldState = true
        main.post {
            if (callLiveForMic()) return@post   // 排队期间拨了号，不误停
            val wv = web
            if (wv == null) { releaseAudioChannel(why); return@post }
            fun once(n: Int) {
                wv.evaluateJavascript(CallJs.STOP_PAGE_MIC_JS) { v ->
                    val r = jsString(v)
                    RunLog.i("通话", "无通话释放页面麦(" + why + ") 结果 " + r.take(200))
                    if (!r.contains("ok=1") && n < 2) main.postDelayed({ once(n + 1) }, 600)
                    else releaseAudioChannel(why)
                }
            }
            once(0)
        }
    }

    fun applyCallControl(hold: Boolean, muted: Boolean, cb: (String) -> Unit) {
        main.post {
            val wv = web
            if (wv == null) { cb("ok=0 no-webview"); return@post }
            wv.evaluateJavascript(CallJs.controlJs(hold, muted)) { v ->
                val r = jsString(v)
                RunLog.i("通话", "通话控制结果 " + r.take(220))
                cb(r)
            }
        }
    }

    /** evaluateJavascript 回来的是 JSON 字符串，老老实实解，别 trim 引号凑合。 */
    private fun jsString(v: String?): String = try {
        if (v == null || v == "null") "null"
        else JSONTokener(v).nextValue()?.toString() ?: "null"
    } catch (e: Exception) { v ?: "null" }

    // 拨号中取消后的一段时间：连接要是迟到接通，轮询一看见就自动挂掉
    @Volatile private var lateHangUntil = 0L
    private var hangupInProgress = false            // 只在 main 上读写
    private val hangupCallbacks = ArrayList<(String) -> Unit>()

    /**
     * 明确挂断，等回执才算挂了（0.5.0 第 1 段，第 23 条）。探针证明点中
     * 可见钮也不够：16:12:57 到 16:13:37 四次 clicked visible=true，通话
     * 一次没结束，旧版照样关页面说「挂了」。现在有界试四次（缓存钮 click →
     * 查确认弹窗/完整 pointer 序列 → 换没点过的候选），每次的候选清单和
     * 实际目标进日志；轮询确认 inCallNow 真变 false 才清意图、才回报 ended，
     * 界面那边也才许关页面。12 秒没回执就回报 failed，意图和暂停/静音
     * 全留着——挂不断的时候把麦偷偷打开，是比挂不断更坏的事。
     *
     * 拨号中还没接通就没通话可等回执：取消状态机、顺手点一下页面上可能
     * 在的挂断钮，再盯 25 秒，连接迟到接通就自动走同一套挂断流程。
     * 结果前缀：ended / failed / cancelled-dialing / not-in-call。
     */
    fun hangUp(cb: (String) -> Unit) {
        main.post {
            if (hangupInProgress) {
                hangupCallbacks.add(cb)
                RunLog.i("通话", "挂断已经在试了，这次点击并进同一轮，不另起一轮乱点")
                return@post
            }
            hangupInProgress = true; hangupCallbacks.add(cb)
            // s247 挂断优先:你亲手挂断立刻清意图、作废排队重拨,不等页面回执。
            // 旧版等回执才清,心跳判僵尸抢在回执前排队重拨,挂了又拨回来。
            userEndedCall = true; explicitCallIntent = false
            NailongPhase.callIntent = false
            try { ctx.getSharedPreferences("call_intent_persist", 0).edit()
                .putBoolean("want", false).apply() } catch (ignored: Exception) {}
            callGen++
            RunLog.i("通话", "你亲手挂断,意图立刻清掉、排队自动重拨作废")
            val t0 = System.currentTimeMillis()
            fun finish(result: String) {
                hangupInProgress = false
                val cbs = ArrayList(hangupCallbacks); hangupCallbacks.clear()
                for (c in cbs) c(result)
            }
            if (!FocusNotif.inCallNow) {
                val wasActive = callActive() || pendingCall
                cancelPendingCall()
                NailongPhase.holdOn = false; NailongPhase.micMuted = false
                try { web?.evaluateJavascript(CallJs.RESET_DOWN_JS, null) }
                catch (ignored: Exception) {}
                try { web?.evaluateJavascript(CallJs.RELEASE_AUDIO_JS, null) }
                catch (ignored: Exception) {}
                releaseAudioChannel("挂断收尾")
                if (wasActive) {
                    lateHangUntil = t0 + 25000
                    web?.evaluateJavascript(CallJs.hangupJs(1)) { v ->
                        RunLog.i("通话", "拨号中取消，顺手点页面上的挂断钮：" + jsString(v).take(240))
                    }
                    RunLog.i("通话", "拨号取消了。连接要是 25 秒内还是迟到接通，我会自动挂掉它")
                    finish("cancelled-dialing")
                } else {
                    RunLog.i("通话", "点挂断时本来就没在通话，意图清干净了")
                    finish("not-in-call")
                }
                return@post
            }
            var attempt = 0
            var lastEvidence = ""
            val attemptAt = longArrayOf(0L, 2000L, 4500L, 7500L)
            fun check() {
                val el = System.currentTimeMillis() - t0
                if (!FocusNotif.inCallNow) {
                    // 回执到了才收尾：意图、暂停/静音、下行增益一起清，
                    // 本地状态和官网通话从这一刻起不再自相矛盾
                    cancelPendingCall()
                    NailongPhase.holdOn = false; NailongPhase.micMuted = false
                    try { web?.evaluateJavascript(CallJs.RESET_DOWN_JS, null) }
                    catch (ignored: Exception) {}
                    try { web?.evaluateJavascript(CallJs.RELEASE_AUDIO_JS, null) }
                    catch (ignored: Exception) {}
                    releaseAudioChannel("挂断收尾")
                    RunLog.i("通话", "挂断回执到了：轮询确认通话真结束了，距点挂断 " + el +
                        "ms，共试 " + attempt + " 次")
                    schedulePostHangupCheck()
                    finish("ended attempts=" + attempt + " ms=" + el)
                    return
                }
                // s277 挂断钮找不到且 pcs=0：试挂过一轮仍无 pc 无麦轨
                // 无电平，这是假通话，本地清状态上闩，不等 12 秒失败
                // 把假状态留给下次打开。真通话 pc 在，不走这条。
                if (el > 4000 && lastPcStates.isEmpty() && lastMicTracks.isEmpty() &&
                    (lastLevelAgeMs < 0 || lastLevelAgeMs > CallLiveness.LEVEL_STALE_MS) &&
                    !callActive()) {
                    RunLog.w("通话", "挂断钮找不到且无连接无麦轨无电平，本地清假通话 | 最后证据 " +
                        lastEvidence.take(200))
                    declareZombieDead("挂断时无pc无麦轨无电平，假通话本地清理")
                    releaseAudioChannel("假通话本地清理")
                    finish("ended fake-call-cleared attempts=" + attempt + " ms=" + el)
                    return
                }
                if (attempt < attemptAt.size && el >= attemptAt[attempt]) {
                    attempt++; val a = attempt
                    val wv = web
                    if (wv == null) {
                        lastEvidence = "no-webview"
                        RunLog.w("通话", "挂断第 " + a + " 次没地方点：WebView 不在了")
                    } else wv.evaluateJavascript(CallJs.hangupJs(a)) { v ->
                        lastEvidence = jsString(v)
                        RunLog.i("通话", "挂断第 " + a + " 次（回执还没到）：" + lastEvidence.take(380))
                    }
                }
                if (el > 12000) {
                    // s247 无回执也清意图、停重拨(挂断优先);页面留着露出网页
                    // 让你亲手挂,守护录音不恢复,迟到再接通60秒内自动挂掉
                    cancelPendingCall()
                    lateHangUntil = t0 + 60000
                    RunLog.w("通话", "挂断没等到回执：试了 " + attempt + " 次、等了 12 秒，" +
                        "轮询还说通话连着。意图已清、不会自动重拨,页面留着让你亲手挂 | 最后证据 " +
                        lastEvidence.take(300))
                    DiagProbe.run(web, "挂断没回执", force = true)
                    finish("failed attempts=" + attempt + " " + lastEvidence.take(200))
                    return
                }
                main.postDelayed({ check() }, 300)
            }
            check()
        }
    }

    /** 挂断后验证回到可拨状态：回不去就当场修，别等下次长按才发现页面躺在
     *  半死状态（12:50 能通、13:10 不能通，中间就是没这一步）。只在回执
     *  到手后排；用户已经重拨了就让路，绝不碰新通话的页面。 */
    private fun schedulePostHangupCheck() {
        main.postDelayed({
            if (FocusNotif.inCallNow || callActive()) return@postDelayed
            if (System.currentTimeMillis() - lastPollOkAt > 5000) return@postDelayed // 熄屏轮询慢,别误判
            if (!callable()) {
                RunLog.w("通话", "挂断 6 秒了页面还没回到可拨状态（健康=" + healthReason +
                    "），我拍张探针" + if (borrowed) "，网页卡开着我不动它" else "并重载修好它")
                DiagProbe.run(web, "挂断后没回到可拨")
                if (!borrowed && SendQueue.pendingBlocksReload(false)) {
                    RunLog.w("通话", "挂断后页面没回可拨,但队列还有活,重载推迟不掐发送(UNKNOWN超龄会放行)")
                    main.postDelayed({ schedulePostHangupCheck() }, 8000)
                } else if (!borrowed) { healthy = false; healthReason = "post-hangup"; reloadNow("post-hangup") }
            } else RunLog.i("通话", "挂断后页面回到可拨状态了，下次长按能直接拨")
        }, 6000)
    }

    private var pollCount = 0; private var pollSlow = 0
    private var pollMax = 0L; private var pollAggAt = 0L
    private val poll = object : Runnable {
        override fun run() {
            val wv = web
            if (wv != null && !pageReady && loadingSince > 0 &&
                System.currentTimeMillis() - loadingSince > 25000 && !FocusNotif.inCallNow) {
                Log.w(TAG, "load stuck 25s, reload")
                pageReady = true; markDead("load-stuck", true)
            }
            // 页面主线程卡住时 evaluateJavascript 不回调，pollInFlight 永久占位
            // 等于轮询整体停摆（什么判定都不会发生）。8 秒没回话就释放并留证据。
            if (pollInFlight && pollInFlightSince > 0 &&
                System.currentTimeMillis() - pollInFlightSince > 8000) {
                pollInFlight = false; pollInFlightSince = 0L
                RunLog.w("网页", "轮询 8 秒没等到页面回话，页面主线程可能卡住了，我释放占位继续探")
            }
            if (wv != null && pageReady && !pollInFlight) {
                pollInFlight = true; pollInFlightSince = System.currentTimeMillis()
                val pollT0 = pollInFlightSince
                val handlePoll: (String?) -> Unit = handlePoll@{ value ->
                    pollInFlight = false; pollInFlightSince = 0L
                    val pollCost = System.currentTimeMillis() - pollT0
                    if (pollCost > 400)
                        RunLog.w("网页", "一轮轮询往返用了 " + pollCost + "ms（正常几十毫秒，页面这会儿很忙）")
                    // 每分钟一行聚合（探针缺的分母）：超线占比从此算得出来，
                    // 超时按 2 秒级定的那些数下次有真数可调
                    pollCount++; if (pollCost > pollMax) pollMax = pollCost
                    if (pollCost > 400) pollSlow++
                    if (System.currentTimeMillis() - pollAggAt > 60_000 && pollAggAt > 0) {
                        RunLog.i("网页", "轮询一分钟 " + pollCount + "轮 超400ms=" + pollSlow +
                            " 最坏=" + pollMax + "ms 通话=" + FocusNotif.inCallNow)
                        pollCount = 0; pollSlow = 0; pollMax = 0; pollAggAt = System.currentTimeMillis()
                    } else if (pollAggAt == 0L) pollAggAt = System.currentTimeMillis()
                    try {
                        if (value == null || value == "null") return@handlePoll
                        val json = JSONTokener(value).nextValue().toString()
                        val o = JSONObject(json)
                        lastUrl = o.optString("url", lastUrl)
                        val status = o.optString("status", "")
                        val name = o.optString("name", "")
                        val login = o.optBoolean("login", false)
                        loggedIn = name.isNotEmpty()
                        lastPollOkAt = System.currentTimeMillis()
                        if (name.isNotEmpty()) lastNameAt = lastPollOkAt
                        loginPageNow = login && name.isEmpty()
                        if (netSeen.size > 600) netSeen.clear()   // 去重表别无限长
                        val net = o.optJSONArray("net")
                        if (net != null) {
                            for (i in 0 until net.length()) {
                                val line = net.optString(i, "")
                                if (line.isNotEmpty() && (netSeen.add(line) ||
                                    line.contains("voice", true) || line.contains("call", true) ||
                                    line.contains("noise", true) || line.contains("rtc", true) ||
                                    line.contains("gum") || line.contains("console"))) {
                                    Log.i(TAG, "netcap " + line)
                                    // 通话建立的关键行落盘：上次事发 rtc/gum 全滚掉了，
                                    // WebRTC 建没建过 pc、麦克风失没失败，无从查起。
                                    // audio 开头的是下行挂载/停滞/重建，16:10 就缺这些行
                                    if (line.startsWith("rtc ") || line.startsWith("gum") ||
                                        line.startsWith("audio ") || line.startsWith("call audio") ||
                                        line.contains("audio-route") || line.contains("console-error"))
                                        RunLog.i("通话", "页面报告 " + line.take(220))
                                }
                            }
                        }
                        val domInCall = o.optBoolean("inCall", false)
                        // s255 判死闩:判死后页面挂断钮陈旧可见报的inCall是弱信号,
                        // 无真连接证据就不采信,防状态翻面自激。DOM变false=页面真
                        // 回可拨,解闩;pc真connected也解闩走正常采信。
                        val hbLatch = o.optJSONObject("hb")
                        fun hbArr(k: String): List<String> {
                            val a = hbLatch?.optJSONArray(k) ?: return emptyList()
                            return (0 until a.length()).map { a.optString(it).substringBefore('/') }
                        }
                        if (!domInCall && deadLatchAt > 0L) {
                            deadLatchAt = 0L
                            RunLog.i("通话", "页面挂断钮消失回到可拨,判死闩解除 | 期间抑制陈旧信号 " +
                                deadLatchSuppressed + " 次")
                            deadLatchSuppressed = 0
                        }
                        val latchSuppress = DeadCallLatch.suppress(deadLatchAt, domInCall,
                            hbArr("pcs"), hbArr("mic"), callActive() || pendingCall)
                        if (latchSuppress) {
                            deadLatchSuppressed++
                            val nowL = System.currentTimeMillis()
                            if (deadLatchLogAt == 0L || nowL - deadLatchLogAt > 30_000) {
                                deadLatchLogAt = nowL
                                RunLog.i("通话", "陈旧页面还报在通话(挂断钮在但连接已关),判死闩不采信" +
                                    " | 已抑制 " + deadLatchSuppressed + " 次,状态保持已结束")
                            }
                        } else if (domInCall && deadLatchAt > 0L) {
                            deadLatchAt = 0L; deadLatchSuppressed = 0
                            RunLog.i("通话", "心跳出现真连接,判死闩解除,按真通话采信")
                        }
                        val inCall = domInCall && !latchSuppress
                        if (inCall != FocusNotif.inCallNow) {
                            FocusNotif.inCallNow = inCall
                            SendQueue.onCallTransition(inCall)
                            Log.i(TAG, "call transition inCall=" + inCall +
                                " intent=" + NailongPhase.callIntent + " showing=" + NailongSession.showing)
                            if (inCall) {
                                if (System.currentTimeMillis() < lateHangUntil &&
                                    !NailongPhase.callIntent) {
                                    // 拨号中点了挂断、它还是迟到接通了：不许装没看见，
                                    // 按同一套挂断流程挂掉，回执一样要等
                                    lateHangUntil = 0L
                                    RunLog.w("通话", "你取消拨号之后这通还是接通了，我立刻挂掉它")
                                    hangUp { r -> RunLog.i("通话", "迟到接通的自动挂断结果：" + r.take(200)) }
                                } else if (callActive()) callConnected()
                                else RunLog.i("通话", "通话接通了（不是我拨的这一轮，可能是网页里亲手拨的）")
                            } else {
                                val dur = if (inCallSince > 0)
                                    (System.currentTimeMillis() - inCallSince) / 1000 else 0
                                RunLog.i("通话", "通话结束了，这通 " + dur + " 秒 | 意图还在=" +
                                    NailongPhase.callIntent + " 页面开着=" + NailongSession.showing)
                                DiagProbe.run(web, "通话刚结束")
                            }
                            if (!inCall && !pendingCall) {
                                // 通话自终(对方挂/网络断):清意图、恢复守护录音;
                                // 长按页若还开着,延迟自关在会话那边处理(Allfather 三种关闭)
                                NailongPhase.callIntent = false
                                NailongPhase.holdOn = false; NailongPhase.micMuted = false
                                try { wv.evaluateJavascript(CallJs.RESET_DOWN_JS, null) }
                                catch (ignored: Exception) {}   // 下行增益复位，下一通不继承静音
                                try { wv.evaluateJavascript(CallJs.RELEASE_AUDIO_JS, null) }
                                catch (ignored: Exception) {}   // 拆 keeper/挂起 ctx，不占通信态
                                releaseAudioChannel("通话自终")
                                try {
                                    val gi = android.content.Intent(ctx, ShellService::class.java)
                                        .setAction(ShellService.ACTION_START)
                                    if (android.os.Build.VERSION.SDK_INT >= 26)
                                        ctx.startForegroundService(gi) else ctx.startService(gi)
                                } catch (e: Exception) { Log.w(TAG, "guard resume", e) }
                            }
                            FocusNotif.officialListener?.run() // 右槽通话素材即时上/下岛
                        }
                        if (inCall && inCallSince == 0L) inCallSince = System.currentTimeMillis()
                        if (!inCall && inCallSince != 0L) {
                            inCallSince = 0L; modeFlipCount = 0
                            lastModeFlipAt = 0L; lastModeSeen = -1; lastRouteAt = 0L
                        }
                        if (inCall) { FocusNotif.callPriority = true
                            FocusNotif.callPriorityAt = System.currentTimeMillis()
                            pendingCall = false; dialing = false }
                        val ci0 = o.optString("callInfo", "")
                        if (ci0.isNotEmpty()) lastCallBtnAt = System.currentTimeMillis()
                        // 点后按钮冒出「上次错误」：旧写法自己重载、满 3 次静默放弃
                        // 还不撤意图。现在统一交状态机换招，阶梯和预算一处管。
                        if (!inCall && callStage == CallStage.WAITING &&
                            System.currentTimeMillis() - clickedAt in 2500..60000 &&
                            ci0.contains("上次错误")) {
                            escalate("点完之后通话钮冒出上次错误", callGen)
                        }
                        val route = o.optString("route", "")
                        if (route.isNotEmpty()) VolumeKeys.route = route // 音量键调哪路看实际出声的链
                        if (route.isNotEmpty() && netSeen.add("route " + route))
                            Log.i(TAG, "audio route=" + route + " inCall=" + inCall)
                        maintainAudioMode() // 模式和路由一处管：扬声器媒体声道，被顶回去再切
                        val callInfo = o.optString("callInfo", "")
                        if (callInfo.isNotEmpty() && netSeen.add("callbtn " + callInfo))
                            Log.i(TAG, "netcap callbtn " + callInfo)
                        // 页面健康判定（十四问收紧）：错误页=死；活要么在通话、要么
                        // 胶囊名字真在、要么是登录页。状态文字或通话钮单独出现不算
                        // ——旧标准任一指标即健康，胶囊先渲染就抢跑拨号（洞四）。
                        // 全空的 15 秒不再是黑箱：跨过 3/8/15 秒各拍一张探针，
                        // 胶囊在不在、DOM 关键节点、可见性全进日志，不记正文。
                        val errPage = o.optBoolean("errPage", false)
                        val bodyLen = o.optInt("bodyLen", -1)
                        if (errPage && !inCall) {
                            if (healthReason != "error-page") markDead("error-page", true)
                            else if (!reloadPending && System.currentTimeMillis() - lastReloadAt > 65000)
                                scheduleReload()
                        } else if (inCall || name.isNotEmpty() || login) {
                            emptySince = 0L; emptyProbeStage = 0
                            markHealthy(if (inCall) "inCall" else if (login && name.isEmpty())
                                "登录页" else "胶囊在")
                        } else if (!inCall) {
                            val nowE = System.currentTimeMillis()
                            if (emptySince == 0L) { emptySince = nowE; emptyProbeStage = 0 }
                            val emptyMs = nowE - emptySince
                            val stage = when {
                                emptyMs > 15000 -> 3
                                emptyMs > 8000 -> 2
                                emptyMs > 3000 -> 1
                                else -> 0
                            }
                            if (stage > emptyProbeStage) {
                                emptyProbeStage = stage
                                RunLog.w("网页", "页面已经 " + (emptyMs / 1000) +
                                    " 秒读不到胶囊名字了 | 通话=" + stageHuman(callStage) +
                                    " bodyLen=" + bodyLen + " 状态长=" + status.length +
                                    " 通话钮=" + callInfo.isNotEmpty() +
                                    (if (callActive()) "（通话中我不判死，状态机有自己的超时）" else ""))
                                DiagProbe.run(web, "页面空了" + (emptyMs / 1000) + "秒")
                            }
                            if (emptyMs > 15000 && nowE - loadingSince > 15000 && !callActive()) {
                                emptySince = nowE; emptyProbeStage = 0
                                Log.w(TAG, "page empty 15s bodyLen=" + bodyLen + " url=" + safeUrl(lastUrl))
                                markDead("empty-shell", true)
                            }
                        }
                        val avSrcPat = o.optString("avSrcPat", "")
                        if (avSrcPat.isNotEmpty() && netSeen.add("avsrc " + avSrcPat))
                            Log.i(TAG, "netcap avsrc " + avSrcPat)
                        val avTag = o.optString("avTag", "")
                        // 整份样本落账:没选中就是 null,pending/failed 明说,
                        // 旧 sha 不许赖着。变的定义含状态和透明度跨档
                        val avO = o.optJSONObject("avSample")
                        val sample = if (avO == null) null else AvatarSample(
                            avO.optString("sha"), avO.optString("shaState", "none"),
                            avO.optDouble("effOpacity"), avO.optBoolean("paused"),
                            avO.optInt("ctMs"), avO.optInt("durMs"),
                            System.currentTimeMillis(), avO.optString("cands"))
                        val oldSample = FocusNotif.pageAvatar
                        FocusNotif.pageAvatar = sample
                        if (sample?.sha != oldSample?.sha ||
                            sample?.shaState != oldSample?.shaState ||
                            ((sample?.effOpacity ?: 0.0) >= 0.9) != ((oldSample?.effOpacity ?: 0.0) >= 0.9)) {
                            Log.i(TAG, "avatar-sync sha=" + (sample?.sha?.take(16)) +
                                " state=" + sample?.shaState + " clip=" +
                                AvatarAssets.clipBySha(sample?.sha) +
                                " 透明=" + sample?.effOpacity + " 暂停=" + sample?.paused)
                            try { FocusNotif.officialListener?.run() } catch (e: Exception) {}
                        }
                        judgeHeartbeat(o, inCall)
                        val avInfo = o.optString("avInfo", "")
                        if (inCall && avInfo.isNotEmpty() && netSeen.add("avinfo " + avInfo.substringBefore(" ct=")))
                            Log.i(TAG, "avinfo " + avInfo)
                        val rtcStats = o.optString("rtcStats", "")
                        if (rtcStats.isNotEmpty() && rtcStats != lastStatsLog) {
                            lastStatsLog = rtcStats; Log.i(TAG, "rtc-stats " + rtcStats)
                            // 落盘聚合：30 秒一行，丢包/补包跳变立刻记。逐行落盘
                            // 通话一小时能写几千行，事后也没人看得动。
                            fun num(k: String): Long =
                                Regex(k + "=(\\d+)").find(rtcStats)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                            val lost = num("lost"); val conc = num("concEvents")
                            val nowS = System.currentTimeMillis()
                            if (lost > lastRtcLost + 20 || conc > lastRtcConc + 10) {
                                RunLog.w("通话", "网络抖了一下：丢包 " + lastRtcLost + "→" + lost +
                                    "，补包事件 " + lastRtcConc + "→" + conc + " | " + rtcStats.take(200))
                                lastRtcLost = lost; lastRtcConc = conc; lastRtcLogAt = nowS
                            } else if (nowS - lastRtcLogAt > 30000 && inCall) {
                                lastRtcLost = lost; lastRtcConc = conc; lastRtcLogAt = nowS
                                RunLog.i("通话", "通话质量（30 秒一行）" + rtcStats.take(220))
                            }
                        }
                        val audInfo = o.optString("audInfo", "")
                        if (inCall && audInfo.isNotEmpty() && audInfo != lastAudLog) { lastAudLog = audInfo; Log.i(TAG, "call-audio " + audInfo) }
                        // 动画素材本地盘点:装机后首个健康状态自动跑,类别/资源变了再跑;
                        // 通话只记一次元素元数据,不下载不扫资源(见 AnimInventory)
                        if (healthy) AnimInventory.observe(ctx, wv, status, inCall,
                            avTag, o.optString("avSrcPat", ""))
                        val now = System.currentTimeMillis()
                        val av = o.optJSONArray("av")
                        if (av != null && av.length() == 4) {
                            avL = av.getDouble(0).toInt(); avT = av.getDouble(1).toInt()
                            avR = av.getDouble(2).toInt(); avB = av.getDouble(3).toInt()
                            hasAvatar = avR - avL >= 30 && avB - avT >= 30
                        } else hasAvatar = false
                        // 通话右槽播本地 call 素材,不再原生截 WebView
                        // 岛旧状态四条修法（探针定因：状态只进不出，70 分钟挂着
                        // 一句旧活儿）。过期显示在 OfficialStatusPolicy，这里管
                        // 源头：空状态清旧值、忙碌词冻住先清节点缓存重扫、重扫
                        // 还不变且屏外空闲才重载。旧版唯一的自愈是「空闲 60 秒
                        // 重载」，忙碌词冻住反而没人管，方向正好反了
                        fun sendingNow() = SendQueue.bubbles()
                            .any { it.state == SendQueue.State.SENDING }
                        fun dropNodeCache(why: String) {
                            try { wv.evaluateJavascript("window.__nlEls=null", null) }
                            catch (ignored: Exception) {}
                            RunLog.i("网页", "清了胶囊节点缓存，下一轮全页重扫 | " + why)
                        }
                        if (status.isEmpty()) {
                            if (statusEmptySince == 0L) statusEmptySince = now
                            else if (now - statusEmptySince > OfficialStatusPolicy.EMPTY_CLEAR_MS &&
                                    lastText.isNotEmpty() && !inCall) {
                                RunLog.w("网页", "状态已经 " +
                                    ((now - statusEmptySince) / 1000) +
                                    " 秒读不到了，旧值不许再挂在岛上 | 健康=" + healthReason)
                                dropNodeCache("空状态太久")
                                FocusNotif.clearOfficial("状态连续读不到")
                                lastText = ""; statusSince = 0L
                            }
                        } else {
                            statusEmptySince = 0L
                            if (status != lastText) {
                                lastText = status; statusSince = now
                                busyRescannedAt = 0L; busyReloadedAt = 0L
                                RunLog.i("网页", "官网状态变成「" + status.take(26) + "」" +
                                    if (inCall) "（通话中）" else "")
                                Log.i(TAG, "web capsule status=\"" + status + "\" name=" + name +
                                        " avatar=" + if (hasAvatar) "$avL,$avT,$avR,$avB" else "none" + " tag=" + avTag)
                                FocusNotif.postOfficial(ctx, status, null)
                            }
                            if (OfficialStatusPolicy.isIdle(status)) {
                                if (idleSince == 0L) idleSince = now
                                else if (now - idleSince > 60000 && now - lastReloadAt > 60000 &&
                                    healthy && !borrowed && !pendingCall && !inCall && !callActive() &&
                                    !NailongSession.showing && !sendingNow()) {
                                    // 内嵌会话空闲与官网不一致时重载重同步(防节流/旧状态)
                                    idleSince = now
                                    reloadNow("空闲陈旧")
                                }
                            } else {
                                idleSince = 0L
                                val frozen = if (statusSince > 0) now - statusSince else 0L
                                if (!inCall && frozen > OfficialStatusPolicy.BUSY_RESCAN_MS &&
                                        busyRescannedAt == 0L) {
                                    busyRescannedAt = now
                                    RunLog.w("网页", "忙碌状态「" + status.take(26) + "」" +
                                        (frozen / 1000) + " 秒没变过，岛已经回常态；" +
                                        "多半是抱着一份死节点或 hidden 页面停推了")
                                    dropNodeCache("忙碌词冻住")
                                } else if (!inCall && frozen > OfficialStatusPolicy.BUSY_RELOAD_MS &&
                                        busyReloadedAt == 0L && healthy && !borrowed &&
                                        !pendingCall && !callActive() &&
                                        !NailongSession.showing && !sendingNow()) {
                                    // 重扫过了还是同一句、页面在屏外、没通话没发送：
                                    // 重载让官网重新推。通话和发送中永远不走到这
                                    busyReloadedAt = now
                                    FocusNotif.clearOfficial("忙碌状态冻了 " + (frozen / 60000) + " 分钟")
                                    lastText = ""; statusSince = 0L
                                    reloadNow("忙碌状态陈旧")
                                }
                            }
                            if (now - lastLogAt > 15000 && status == lastText) {
                                lastLogAt = now
                                Log.i(TAG, "web capsule steady url=" + safeUrl(lastUrl) + " name=" + name +
                                        " status=\"" + status + "\" loginPage=" + login +
                                        " avatar=" + hasAvatar + " health=" + healthReason +
                                        " reloads=" + reloadAttempts)
                            }
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "js parse", e)
                    }
                }
                // 先发一句短调用；页面重载过、函数没了才把几十 KB 的安装串发过去
                wv.evaluateJavascript(JS_CALL) { v ->
                    if (v != null && v.contains("__nlNeedInstall"))
                        wv.evaluateJavascript(JS_INSTALL, handlePoll)
                    else handlePoll(v)
                }
            }
            // 通话/会话打开/页面不健康:900ms不变(帧率和恢复速度不动)。
            // 健康空闲:DOM变化由MutationObserver推送即时轮询,这里1800ms兜底足够
            if (!borrowed && web?.visibility == View.VISIBLE &&
                    System.currentTimeMillis() >= effectiveWakeUntil()) {
                web?.visibility = View.INVISIBLE
                if (wakeUntil > 0 || callWakeUntil > 0) {
                    wakeUntil = 0; callWakeUntil = 0
                    RunLog.i("送达", "页面处理完了,退回屏外 INVISIBLE | 最后租约=" + wakeWhy)
                }
            }
            val fast = FocusNotif.inCallNow || !healthy || NailongSession.showing || pendingCall
            val screenOff = try { !(ctx.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager).isInteractive } catch (e: Exception) { false }
            // 熄屏且没通话:8s心跳保健康检测就够,亮屏后DOM推送/下轮立刻恢复
            SendQueue.kick("poll")   // 队列空了它第一行就返回，不新开定时器
            main.postDelayed(this, if (fast) 900 else if (screenOff) 8000 else 1800)
        }
    }

    /** JS MutationObserver 推送:页面文字/结构变了就提前轮询,替代空闲时高频全页扫描。 */
    inner class PageBridge {
        @android.webkit.JavascriptInterface
        fun saveDownload(name: String, mime: String, b64: String) =
            WebDownload.saveBase64(ctx, name, mime, b64)
        /** 页面编辑框聚焦/失焦（只布尔）。聚焦且网页露出就叫键盘。 */
        @android.webkit.JavascriptInterface
        fun editableFocused(on: Boolean) {
            if (on) {
                editableFocused = true
                web?.let { showKeyboard(it, "页面编辑框聚焦") }
            } else {
                // focusout/focusin 竞态与页面重渲染会闪一下失焦,晚清
                main.postDelayed({ if (!editableFocused) return@postDelayed
                    // 期间没再聚焦才真清:用页面当前焦点复核
                    web?.evaluateJavascript(
                      "(function(){var e=document.activeElement;return !!(e&&(e.tagName==='INPUT'||e.tagName==='TEXTAREA'||e.isContentEditable))})()") { v ->
                        if (v != "true") editableFocused = false }
                }, 300)
            }
        }
        /** 页面选区有无（只布尔，不记内容）。选字中滑退判定让行。 */
        @android.webkit.JavascriptInterface
        fun selectionActive(on: Boolean) { selectionActive = on }
        @android.webkit.JavascriptInterface
        fun pageChanged() {
            if (FocusNotif.inCallNow || pollInFlight) return // 通话已900ms定频,推送只添乱
            main.removeCallbacks(poll)
            main.postDelayed(poll, 60)
        }

        /** 岛字幕:官方页面里的真文字(见 CaptionJs 三级来源)。只进内存,日志不记内容。 */
        @android.webkit.JavascriptInterface
        fun caption(id: String, text: String, source: String, speaking: Boolean) {
            Log.i(TAG, "caption src=" + source + " len=" + text.length + " speaking=" + speaking)
            FocusNotif.postCaption(id, text, speaking)
        }

        /** s144 网页消息里的文件清单;s220日志记个数/kind/名字形态,不记文件名正文。 */
        @android.webkit.JavascriptInterface
        fun captionFiles(id: String, json: String) {
            try {
                val arr = org.json.JSONArray(json)
                val shapes = (0 until arr.length()).map { i ->
                    val o = arr.optJSONObject(i)
                    val nm = o?.optString("name") ?: ""
                    (o?.optString("kind")?.ifEmpty { "-" } ?: "-") + "/" +
                        if (ChatStreamView.WebFile.isHashy(nm)) "hash" else "real" +
                        "/len" + nm.length +
                        "/text" + (o?.optString("text")?.length ?: 0)
                }
                RunLog.i("文件卡", "上报 " + arr.length() + " 个 " + shapes.joinToString(","))
            } catch (ignored: Exception) {}
            FocusNotif.postCaptionFiles(id, json)
        }

        @android.webkit.JavascriptInterface
        fun captionDiag(line: String) {
            Log.i(TAG, "caption-diag " + line)
            // 字幕诊断落盘（脚本只记长度/哈希/计数，正文不进），高频的电平
            // 行除外。页面脚本一行不用改。
            if (!line.startsWith("levels ") || line.contains("err") || line.contains("analyser"))
                RunLog.i("网页", "字幕诊断 " + line.take(400))
        }

        /** 真电平 30Hz 小包(见 CallJs)。只写内存包络,不记内容。 */
        @android.webkit.JavascriptInterface
        fun levels(mic: Double, remote: Double, bands: String, source: String,
                   peak: Double, remotePeak: Double) {
            AudioLevels.onPacket(mic, remote, bands, source, peak, remotePeak)
        }

        // 送达队列的桥（十四问集成）。sendJournal 同步回字符串：
        // 页面在等它把基线和点击时刻 fsync 落盘，桥不回 ok 就不许点发送
        @android.webkit.JavascriptInterface
        fun sendJournal(id: String, baselineJson: String): String =
            SendQueue.bridgeJournal(id, baselineJson)

        @android.webkit.JavascriptInterface
        fun sendAttempt(id: String, json: String) { SendQueue.bridgeAttempt(id, json) }
        /** s114原生触摸:JS给相对分数,原生乘WebView宽高dispatch真触摸。同步等主线程做完。 */
        @android.webkit.JavascriptInterface
        fun nativeTap(xFrac: Double, yFrac: Double): String {
            val latch = java.util.concurrent.CountDownLatch(1); var out = "ok=0"
            main.post { try { val wv = web
                if (wv != null && wv.width > 0) {
                    val x = (xFrac * wv.width).toFloat(); val y = (yFrac * wv.height).toFloat()
                    val now = android.os.SystemClock.uptimeMillis()
                    val d = android.view.MotionEvent.obtain(now, now, android.view.MotionEvent.ACTION_DOWN, x, y, 0)
                    wv.dispatchTouchEvent(d); d.recycle()
                    val u = android.view.MotionEvent.obtain(now, now + 60, android.view.MotionEvent.ACTION_UP, x, y, 0)
                    wv.dispatchTouchEvent(u); u.recycle(); out = "ok=1 native-tap"
                } } catch (e: Exception) { out = "ok=0 " + e.message }
                latch.countDown() }
            latch.await(2, java.util.concurrent.TimeUnit.SECONDS); return out
        }
        /** s114剪贴板粘贴:原剪贴板先存后恢复+敏感标记,KEYCODE_PASTE真粘。 */
        @android.webkit.JavascriptInterface
        fun nativePaste(text: String): String {
            val latch = java.util.concurrent.CountDownLatch(1); var out = "ok=0"
            main.post { try { val wv = web
                if (wv == null) { out = "ok=0 no-webview"; latch.countDown(); return@post }
                val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                val old = cm.primaryClip
                val clip = android.content.ClipData.newPlainText("send", text)
                if (android.os.Build.VERSION.SDK_INT >= 33) clip.description.extras =
                    android.os.PersistableBundle().apply {
                        putBoolean(android.content.ClipDescription.EXTRA_IS_SENSITIVE, true) }
                cm.setPrimaryClip(clip); wv.requestFocus()
                val now = android.os.SystemClock.uptimeMillis()
                wv.dispatchKeyEvent(android.view.KeyEvent(now, now, android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_PASTE, 0))
                wv.dispatchKeyEvent(android.view.KeyEvent(now, now + 40, android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_PASTE, 0))
                main.postDelayed({ try {
                    // 恢复前确认剪贴板仍是自己写的那份:期间用户复制了别的就不许覆盖
                    val cur = cm.primaryClip
                    val curText = if (cur != null && cur.itemCount > 0)
                        cur.getItemAt(0).coerceToText(ctx)?.toString() else null
                    if (curText == text) {
                        if (old != null) cm.setPrimaryClip(old)
                        else cm.setPrimaryClip(android.content.ClipData.newPlainText("", ""))
                    } else RunLog.i("发送", "剪贴板已被新内容占用,不恢复旧剪贴板")
                    } catch (ignored: Exception) {} }, 800)
                out = "ok=1 native-paste"
            } catch (e: Exception) { out = "ok=0 " + e.message }; latch.countDown() }
            latch.await(2, java.util.concurrent.TimeUnit.SECONDS); return out
        }
        @android.webkit.JavascriptInterface
        fun nativeEnter(): String {
            val latch = java.util.concurrent.CountDownLatch(1); var out = "ok=0"
            main.post { try { val wv = web; val now = android.os.SystemClock.uptimeMillis()
                if (wv == null) { out = "ok=0 no-webview" } else {
                wv.dispatchKeyEvent(android.view.KeyEvent(now, now, android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_ENTER, 0))
                wv.dispatchKeyEvent(android.view.KeyEvent(now, now + 40, android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_ENTER, 0))
                out = "ok=1 native-enter" } } catch (e: Exception) { out = "ok=0 " + e.message }
                latch.countDown() }
            latch.await(2, java.util.concurrent.TimeUnit.SECONDS); return out
        }

        @android.webkit.JavascriptInterface
        fun sendAck(id: String, json: String) { SendQueue.bridgeAck(id, json) }

        @android.webkit.JavascriptInterface
        fun sendImage(id: String): String = SendQueue.bridgeImage(id)

        @android.webkit.JavascriptInterface
        fun sendFile(id: String): String = SendQueue.bridgeImage(id)
        @android.webkit.JavascriptInterface
        fun sendFileChunk(id: String, offset: Long, len: Int): String =
            SendQueue.bridgeFileChunk(id, offset, len)

        @android.webkit.JavascriptInterface
        fun sendAttachSeen(id: String, json: String) { SendQueue.bridgeAttachSeen(id, json) }
    }

    companion object {
        private const val TAG = "NailongWebCapsule"
        private const val CALL_BUDGET_MS = 90000L   // 拨号总预算：到点明说失败，绝不无限「正在接通」
        // 点通话钮：连接中界面里「取消/挂断」也带通话字样，旧写法不分辨，
        // 重复长按真可能把正在建立的连接点取消（洞三）。这里先排除它们，
        // 禁用状态单独回报，状态机才分得清「没钮」和「钮在但不让点」。
        private const val CALL_JS =
            "(function(){try{try{if(window.__nlEnsureCtx)window.__nlEnsureCtx();}catch(e){}" +
            "var btns=document.querySelectorAll('button,a,[role=button]');var dis='';" +
            "for(var i=0;i<btns.length;i++){var e=btns[i];var r=e.getBoundingClientRect();" +
            "if(r.width<=0||r.height<=0)continue;" +
            "var lab=((e.getAttribute('aria-label')||'')+' '+(e.title||'')+' '+(e.innerText||'')).trim();" +
            "if(/挂断|结束通话|取消|end call|hang up|cancel/i.test(lab))continue;" +
            "if(/通话|电话|call|voice/i.test(lab)){" +
            "if(e.disabled||e.getAttribute('aria-disabled')==='true'){dis=lab.slice(0,40);continue;}" +
            "if(/上次错误|失败|刷新|error/i.test(lab))return 'error:'+lab.slice(0,60);" +
            "e.click();return 'clicked:'+lab.slice(0,40);}}" +
            "return dis?('disabled:'+dis):'notfound';}catch(err){return 'err:'+err;}})()"
        const val HOME = "https://muse.ai/"
        // 选字/编辑状态探针：只报布尔不报内容。HIG edit-menus：优先
        // 系统编辑菜单、长按唤出、非编辑文字也要能选能复制——咱们不
        // 自制复制菜单，只把系统菜单的路（焦点+手势让行）修通。
        // s181 网页裸MD文本页正常渲染:整页只有一个pre且像markdown才动手,不碰正常页面
        const val MD_RENDER_JS = """
(function(){try{if(window.__nlMdDone)return;var pre=document.querySelector('body>pre');
if(!pre||document.body.children.length>2)return;var t=pre.textContent||'';
if(!/^#{1,6} |\n#{1,6} |\n[-*] |\n\|/.test(t))return;window.__nlMdDone=1;
function esc(s){return s.replace(/&/g,'&amp;').replace(/</g,'&lt;');}
function inl(s){return esc(s).replace(/\*\*([^*]+)\*\*/g,'<b>$1</b>')
 .replace(/`([^`]+)`/g,'<code>$1</code>')
 .replace(/\[([^\]]+)\]\(([^)]+)\)/g,'<a href="$2">$1</a>');}
var lines=t.split('\n'),out=[],code=false;
for(var i=0;i<lines.length;i++){var l=lines[i];
 if(l.trim().indexOf('```')===0){out.push(code?'</pre>':'<pre>');code=!code;continue;}
 if(code){out.push(esc(l));continue;}
 var m=l.match(/^(#{1,6})\s+(.*)/);
 if(m){out.push('<h'+m[1].length+'>'+inl(m[2])+'</h'+m[1].length+'>');continue;}
 if(/^\s*[-*+]\s+/.test(l)){out.push('<li>'+inl(l.replace(/^\s*[-*+]\s+/,''))+'</li>');continue;}
 if(l.trim().charAt(0)==='|'){var c=l.trim().replace(/^\||\|$/g,'').split('|');
  if(c.every(function(x){return /^:?-{2,}:?$/.test(x.trim());}))continue;
  out.push('<div>'+c.map(function(x){return inl(x.trim());}).join(' &nbsp; ')+'</div>');continue;}
 if(!l.trim()){out.push('<br>');continue;}
 out.push('<p>'+inl(l.trim())+'</p>');}
var d=document.createElement('div');
d.style.cssText='padding:20px 18px 60px;font:16px/1.55 -apple-system,sans-serif;color:#eee;word-break:break-word';
d.innerHTML=out.join('\n');pre.replaceWith(d);}catch(e){}})();
"""
        const val SELECTION_JS = """
try{if(!window.__nlSelHook){window.__nlSelHook=1;
var __nlEd=function(e){return !!(e&&(e.tagName==='INPUT'||e.tagName==='TEXTAREA'||e.isContentEditable));};
document.addEventListener('focusin',function(e){
 try{if(window.NailongBridge&&window.NailongBridge.editableFocused)
  window.NailongBridge.editableFocused(__nlEd(e.target));}catch(_){}},true);
document.addEventListener('focusout',function(e){
 try{if(window.NailongBridge&&window.NailongBridge.editableFocused)
  window.NailongBridge.editableFocused(false);}catch(_){}},true);
var __nlSelT=0;
document.addEventListener('selectionchange',function(){
 var now=Date.now();if(now-__nlSelT<120)return;__nlSelT=now;
 try{var s=window.getSelection();
  if(window.NailongBridge&&window.NailongBridge.selectionActive)
   window.NailongBridge.selectionActive(!!(s&&!s.isCollapsed&&String(s).length>0));
 }catch(_){}});
}}catch(e){}
"""
        private var instance: WebCapsule? = null

        @JvmStatic @Synchronized fun get(c: Context): WebCapsule {
            if (instance == null) instance = WebCapsule(c)
            return instance!!
        }

        @JvmStatic fun configure(w: WebView): WebSettings {
            // v39:键盘/复制的 View 层地基。以前没显式开，悬浮窗里
            // WebView 拿不到触摸焦点，长按选字和点输入框都半死。
            w.isFocusable = true
            w.isFocusableInTouchMode = true
            w.isLongClickable = true
            val s = w.settings
            s.javaScriptEnabled = true
            s.domStorageEnabled = true
            @Suppress("DEPRECATION") s.databaseEnabled = true
            s.loadWithOverviewMode = true
            s.useWideViewPort = true
            s.mediaPlaybackRequiresUserGesture = false
            s.offscreenPreRaster = true   // 屏外预栅格化,挪回来少闪一帧黑
            s.cacheMode = WebSettings.LOAD_DEFAULT   // 重载阶梯靠缓存快回来，别每次全量下
            s.userAgentString = "Mozilla/5.0 (Linux; Android 14; Mobile) " +
                    "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Mobile Safari/537.36"
            val cm = CookieManager.getInstance()
            cm.setAcceptCookie(true)
            cm.setAcceptThirdPartyCookies(w, true)
            return s
        }

        // 官方深色渲染（2026-12-21 缓存代码实证）：头像素材有 url_dark/url_light
        // 两套，组件类名带 dark:mix-blend-lighten。内嵌页一直跑浅色，所以抓到的
        // 全是白底 url_light，官方 App 深色下用的是黑底那套。页面切深色后它自己
        // 会下深色素材，AnimInventory 顺着元素抓回来，不做逐像素换底。
        const val CALL_WINDOW_PROBE_JS = """
(function(){try{
 function lab(e){return (e.getAttribute&&((e.getAttribute('aria-label')||'')+' '+(e.getAttribute('title')||''))||'')+' '+(e.textContent||'').slice(0,20);}
 function rect(e){var r=e.getBoundingClientRect();return Math.round(r.left)+','+Math.round(r.top)+' '+Math.round(r.width)+'x'+Math.round(r.height);}
 var out=[];
 var btns=document.querySelectorAll('button,[role=button]');
 var hang=null;
 for(var i=0;i<btns.length;i++){if(/挂断|结束通话|end call|hang up/i.test(lab(btns[i]))){hang=btns[i];break;}}
 if(hang){var e=hang;for(var d=0;d<7&&e&&e!==document.body;d++,e=e.parentElement){
   var cs=getComputedStyle(e);
   out.push('祖先'+d+' '+e.tagName+' pos='+cs.position+' z='+cs.zIndex+' '+rect(e)+' cls='+String(e.className||'').slice(0,60));}}
 else out.push('没找到挂断钮');
 var fixed=[];
 document.querySelectorAll('div,nav,footer,header').forEach(function(e){
   var cs=getComputedStyle(e);if(cs.position!=='fixed')return;
   var r=e.getBoundingClientRect();
   if(r.width>innerWidth*0.6&&r.height>30&&r.height<160&&r.bottom>innerHeight-40)
     fixed.push(e.tagName+' '+rect(e)+' btns='+e.querySelectorAll('button,[role=button],a').length+' cls='+String(e.className||'').slice(0,60));});
 out.push('贴底fixed=['+fixed.slice(0,5).join(' | ')+'] 视口='+innerWidth+'x'+innerHeight);
 return out.join(' || ');
}catch(e){return 'err '+String(e);}})()
"""
        const val DARK_JS = """
try{if(!window.__nlDark){window.__nlDark=1;
 var om=window.matchMedia;
 window.matchMedia=function(q){
  if(/prefers-color-scheme/.test(q)){
   return {matches:/dark/.test(q),media:q,onchange:null,
    addEventListener:function(){},removeEventListener:function(){},
    addListener:function(){},removeListener:function(){},dispatchEvent:function(){return false;}};}
  return om.call(window,q);};
 try{localStorage.setItem('theme','dark');}catch(e){}
}
var de=document.documentElement;
if(de){de.classList.add('dark');de.classList.remove('light');
 de.style.colorScheme='dark';de.setAttribute('data-theme','dark');}
}catch(e){}
// 深色素材探针十四问退役(卡顿报告第二段):它每次页面加载4秒后把页面最多60个
// 脚本全 fetch 下来扫文本,重载阶梯一跑就是几十个请求加一堆字符串扫描,
// 通话连接最吃紧的时候抢核。深色主题强制保留,素材盘点 AnimInventory 还在。
"""

        // JS：定位胶囊。名字节点顶部居中 → 状态行在其下方短文本；
        // 头像=名字上方近方形 img/canvas/svg/video。只回文字与坐标。
        private val JS: String =
            "(function(){try{" +
            "if(!window.__nlHook){window.__nlHook=1;window.__nlNet=[];" +
            "var pat=function(u){try{var x=new URL(u,location.href);" +
            "return x.host+x.pathname.replace(/[/][0-9a-fA-F-]{16,}/g,'/:id').replace(/[/][0-9]+/g,'/:n');}catch(e){return 'badurl';}};" +
            "window.__nlPat=pat;" +
            "var rec=function(s){if(window.__nlNet.length<200)window.__nlNet.push(s);};window.__nlRec=rec;" +
            "var of=window.fetch;if(of){window.fetch=function(i,init){" +
            "try{rec('fetch '+((init&&init.method)||(i&&i.method)||'GET')+' '+pat((i&&i.url)||i));}catch(e){}" +
            "return of.apply(this,arguments).then(function(r){" +
            "try{rec('fetch-resp '+r.status+' '+pat(r.url)+' '+(r.headers.get('content-type')||''));" +
            // 两段回执的网络证据:非 GET 请求 2xx 的时刻。乐观消息在请求成功
            // 之前就画,这个数是「官网真收到了」最接近的实物
            "var __m=((init&&init.method)||(i&&i.method)||'GET').toUpperCase();" +
            "if(__m!=='GET'&&r.status>=200&&r.status<300&&!/heartbeat|ping|keepalive/i.test(r.url||''))window.__nlNetOkAt=Date.now();}catch(e){}return r;});};}" +
            "var oo=XMLHttpRequest.prototype.open;" +
            "XMLHttpRequest.prototype.open=function(m,u){try{rec('xhr '+m+' '+pat(u));" +
            "this.__m=(m||'GET').toUpperCase();this.__u=String(u||'');" +
            "this.addEventListener('load',function(){try{if(this.__m!=='GET'&&this.status>=200&&this.status<300&&!/heartbeat|ping|keepalive/i.test(this.__u))window.__nlNetOkAt=Date.now();}catch(e){}});}catch(e){}" +
            "return oo.apply(this,arguments);};" +
            "var OW=window.WebSocket;if(OW){window.WebSocket=function(u,p){" +
            "try{rec('ws '+pat(u));}catch(e){}return p?new OW(u,p):new OW(u);};" +
            "window.WebSocket.prototype=OW.prototype;" +
            "['CONNECTING','OPEN','CLOSING','CLOSED'].forEach(function(k){window.WebSocket[k]=OW[k];});}" +
            "var OE=window.EventSource;if(OE){window.EventSource=function(u,c){" +
            "try{rec('sse '+pat(u));}catch(e){}return new OE(u,c);};" +
            "window.EventSource.prototype=OE.prototype;}}" +

            // 下行播放链（预建媒体 AudioContext、keeper、环形缓冲、可重建挂载、
            // 存活检查）全在 CallJs.AUDIO_INSTALL。旧版它埋在这串拼接里，流 id
            // 守卫把第二通起的远端轨挡在链外还没人看得见（探针 16:10 定因）。
            CallJs.AUDIO_INSTALL +
            "try{if(window.__nlAudioTick)window.__nlAudioTick();}catch(e){}" +
            // 页面audio只静音、绝不断开/暂停:断开会让WebAudio远端流变全零(09:07日志实证)。keeper同理保活。
            "try{if(window.__nlRoute&&window.__nlRoute.indexOf('webaudio')===0){" +
            "if(window.__nlCtx&&window.__nlCtx.state==='suspended'){var rr=window.__nlCtx.resume();if(rr&&rr.catch)rr.catch(function(){});}" +
            "document.querySelectorAll('audio,video').forEach(function(m){" +
            "if(m.srcObject){try{m.muted=true;if(m.paused){var pp=m.play();if(pp&&pp.catch)pp.catch(function(){});}}catch(e){}}});" +
            "if(window.__nlAn){var buf=new Float32Array(window.__nlAn.fftSize);window.__nlAn.getFloatTimeDomainData(buf);" +
            "var sum=0;for(var q=0;q<buf.length;q++)sum+=buf[q]*buf[q];window.__nlRms=Math.sqrt(sum/buf.length);" +
            "if(window.__nlRms>0.002&&!window.__nlLevelLogged){window.__nlLevelLogged=1;(window.__nlRec||function(){} )('call-audio-level rms='+window.__nlRms.toFixed(4)+' ctx='+(window.__nlCtx&&window.__nlCtx.state));}}" +
            // 每5s采一次:各media轨静音状态(证明只有WebAudio出声)+WebRTC丢包/抖动/PLC,把沙沙声网络那条变数字
            "if(Date.now()-(window.__nlStatAt||0)>5000){window.__nlStatAt=Date.now();" +
            "var ms=[];document.querySelectorAll('audio,video').forEach(function(m){if(m.srcObject)ms.push(m.tagName+(m.id?'#'+m.id:'')+':muted='+m.muted+':paused='+m.paused);});" +
            "window.__nlAudInfo='rms='+((window.__nlRms||0).toFixed(4))+' live='+(window.__nlLiveInfo||'-')+' tracks=['+ms.join(' ')+']';" +
            "if(window.__nlPc&&window.__nlPc.getStats){window.__nlPc.getStats().then(function(st){st.forEach(function(r){" +
            "if(r.type==='inbound-rtp'&&r.kind==='audio'){window.__nlRtcStats='lost='+r.packetsLost+' recv='+r.packetsReceived+' jitter='+(r.jitter||0).toFixed(4)+' concealed='+(r.concealedSamples||0)+'/'+(r.totalSamplesReceived||0)+' silentConc='+(r.silentConcealedSamples||0)+' discarded='+(r.packetsDiscarded||0)+' concEvents='+(r.concealmentEvents||0)+' jbDelay='+(r.jitterBufferDelay||0).toFixed(2)+' jbEmit='+(r.jitterBufferEmittedCount||0)+' level='+(r.audioLevel||0).toFixed(3)+' proto='+(window.__nlProto||'?')+' zeroQ='+(window.__nlZeroQ||'-')+' live='+(window.__nlLiveInfo||'-');}if(r.type==='candidate-pair'&&(r.nominated||r.selected)){st.forEach(function(c){if(c.id===r.remoteCandidateId)window.__nlProto=c.protocol+'/'+(c.candidateType||'');});}});}).catch(function(){});}}" +
            "}}catch(e){}" +
            // DOM变化推送(防抖400ms):空闲时不用高频全页扫描等状态变化
            "try{if(!window.__nlObs&&document.body&&window.NailongBridge){window.__nlObs=new MutationObserver(function(){" +
            "clearTimeout(window.__nlObsT);window.__nlObsT=setTimeout(function(){try{window.NailongBridge.pageChanged();}catch(e){}},400);" +
            "clearTimeout(window.__nlCapT);window.__nlCapT=setTimeout(function(){try{if(window.__nlCapScan)window.__nlCapScan();}catch(e){}},200);});" +
            SendJs.ACK_INSTALL +
            CaptionJs.INSTALL +
            "window.__nlObs.observe(document.body,{subtree:true,characterData:true,childList:true});}}catch(e){}" +
            CallJs.LEVEL_INSTALL +
            JsFix.AVATAR_LIB +
            "var W=innerWidth,H=innerHeight,dpr=devicePixelRatio||1;" +
            "function vis(e){var r=e.getBoundingClientRect();return r.width>0&&r.height>0;}" +
            // 胶囊专用验活：官网 DOM 里同时挂着好几份胶囊，探针拍到过 opacity 0
            // 的副本，光看 rect 会把幽灵节点当真身。沿祖先查七层 computed style，
            // 只在候选已经过了文字和几何过滤后才调，不给全页扫描添负担
            "function visSt(e){try{var r=e.getBoundingClientRect();if(r.width<=0||r.height<=0)return false;" +
            "var n=e,dep=0;while(n&&n.nodeType===1&&dep<7){var cs=getComputedStyle(n);" +
            "if(cs.display==='none'||cs.visibility==='hidden'||parseFloat(cs.opacity||'1')<=0.05)return false;" +
            "n=n.parentElement;dep++;}return true;}catch(err){return vis(e);}}" +
            "function txt(e){return (e.textContent||'').trim();}" +
            // 元素缓存最长活 30 秒（第 2 段，探针定因）：十四问把过期删了之后，
            // React 换一份胶囊渲染、旧的那份还连在 DOM 上，咱们就抱着一份再也
            // 不会更新的节点读到天荒地老，岛挂了 70 分钟旧状态。空闲时半分钟
            // 重扫一遍不贵；通话中放宽到两分钟，稳态别自找卡。at 只在真重扫时
            // 写，命中时不许顺手刷新，不然过期永远到不了
            "var __c=window.__nlEls;var __ttl=window.__nlInCall?120000:30000;" +
            "var __hit=__c&&__c.name&&__c.name.isConnected&&__c.st&&__c.st.isConnected&&(Date.now()-(__c.at||0)<__ttl);" +
            "var all=__hit?[]:document.querySelectorAll('div,span,p,h1,h2,a,button');" +
            "var name=__hit?__c.name:null,nr=__hit?__c.name.getBoundingClientRect():null;" +
            "if(__hit&&(!nr||nr.width<=0)){__hit=false;name=null;nr=null;all=document.querySelectorAll('div,span,p,h1,h2,a,button');}" +
            "for(var i=0;i<all.length;i++){var e=all[i];if(!vis(e))continue;" +
            "var t=txt(e);if(t!=='Muse'&&t!=='奶龙')continue;" +
            "var r=e.getBoundingClientRect();" +
            "if(r.top>H*0.4)continue;var cx=r.left+r.width/2;" +
            "if(cx<W*0.3||cx>W*0.7)continue;if(!visSt(e))continue;" +
            "if(!nr||r.top<nr.top){name=e;nr=r;}}" +
            "var status='',sr=null,se=null;" +
            "if(__hit){se=__c.st;status=txt(se).replace(/^[✨⭐🌟·•\\s]+/,'');" +
            "if(status.length<2||status.length>26||!visSt(se)||!visSt(__c.name)){__hit=false;status='';se=null;name=null;nr=null;all=document.querySelectorAll('div,span,p,h1,h2,a,button');" +
            // 缓存的名字也一起作废了，这一轮得把名字重扫出来，不然状态没锚点
            "for(var i=0;i<all.length;i++){var e=all[i];if(!vis(e))continue;var t=txt(e);if(t!=='Muse'&&t!=='奶龙')continue;" +
            "var r=e.getBoundingClientRect();if(r.top>H*0.4)continue;var cx=r.left+r.width/2;if(cx<W*0.3||cx>W*0.7)continue;" +
            "if(!visSt(e))continue;if(!nr||r.top<nr.top){name=e;nr=r;}}}}" +
            "if(nr&&!__hit){var best=1e9;" +
            "for(var i=0;i<all.length;i++){var e=all[i];if(e===name||!vis(e))continue;" +
            "var t=txt(e).replace(/^[✨⭐🌟·•\\s]+/,'');" +
            "if(t.length<2||t.length>26||t==='Muse'||t==='奶龙')continue;" +
            "if(/[。！？]/.test(t))continue;" +
            "if(e.children.length>2)continue;" +
            "var r=e.getBoundingClientRect();" +
            "var dy=r.top-(nr.top+nr.height/2);" +
            "if(dy<-6||dy>H*0.045)continue;if(r.height>42)continue;if(/^(你|奶龙|Muse)[：:]/.test(t))continue;" +
            "var dx=Math.abs(r.left+r.width/2-(nr.left+nr.width/2));" +
            "if(dx>W*0.22)continue;if(!visSt(e))continue;" +
            // 「空闲中」的 +60 罚分删了：选节点时故意躲开空闲词，等于系统性地
            // 偏向忙碌词，任务结束岛也回不了常态。空闲词要认领，不要躲
            "var score=Math.abs(dy-H*0.025)+dx/2;" +
            "if(score<best){best=score;status=t;sr=r;se=e;}}}" +
            "if(name&&se&&!__hit)window.__nlEls={name:name,st:se,at:Date.now()};" +
            // 挂断钮缓存:通话中每900ms扫全部按钮+逐个量布局太浪费,缓存活着就只验它一个
            "var inCallEarly=false;try{var __hb=window.__nlHangBtn;" +
            "if(__hb&&__hb.isConnected&&visSt(__hb))inCallEarly=true;" +
            "else{window.__nlHangBtn=null;var bb0=document.querySelectorAll('button,[role=button]');" +
            "for(var i=0;i<bb0.length;i++){var l0=((bb0[i].getAttribute('aria-label')||'')+' '+(bb0[i].title||'')+' '+txt(bb0[i]));" +
            "if(/挂断|结束通话|end call|hang up/i.test(l0)&&visSt(bb0[i])){inCallEarly=true;window.__nlHangBtn=bb0[i];break;}}}" +
            "}catch(e){}" +
            "var av=null,ar=null,avBig=false,cav=null;" +
            "if(inCallEarly){var imgs2=document.querySelectorAll('img,canvas,video');var ba2=0;" +
            "for(var i=0;i<imgs2.length;i++){var e=imgs2[i];if(!vis(e))continue;" +
            "var r=e.getBoundingClientRect();" +
            "if(r.width<W*0.22||r.height<H*0.15)continue;" +
            "var ratio2=r.width/Math.max(1,r.height);if(ratio2<0.4||ratio2>1.4)continue;" +
            "var area=r.width*r.height;if(area>ba2){ba2=area;cav=e;avBig=true;}}}" +
            "var __avCands=[];var __avPick=null;" +
            "if(nr){var imgs=document.querySelectorAll('img,canvas,svg,video');" +
            // 候选先量全再选:有效透明度连乘、暂停、几何全带上,判定在
            // __nlPickAvatar(跟原生 AvatarPick 一份数)。旧评分透明度不进
            // 分数、暂停罚分被自家节能抹平,交叉淡化期选谁全靠几何
            "for(var i=0;i<imgs.length;i++){var e=imgs[i];if(!vis(e))continue;" +
            "var r=e.getBoundingClientRect();" +
            "if(r.width<W*0.05||r.width>W*0.35||r.height<W*0.05||r.height>W*0.35)continue;" +
            "var ratio=r.width/Math.max(1,r.height);if(ratio<0.6||ratio>1.6)continue;" +
            "if(Math.abs(r.left+r.width/2-(nr.left+nr.width/2))>W*0.2)continue;" +
            "__avCands.push({el:e,rect:r,id:(e.currentSrc||e.src||(e.tagName+'@'+Math.round(r.left)+','+Math.round(r.top)))," +
            "isVideo:e.tagName==='VIDEO',effOpacity:window.__nlEffOpacity(e)," +
            "paused:!!e.paused,ended:!!e.ended,readyState:e.readyState||0," +
            "geom:Math.abs(r.left+r.width/2-(nr.left+nr.width/2))+Math.abs(r.top+r.height/2-(nr.top-W*0.1))});}" +
            "__avPick=window.__nlPickAvatar(__avCands,window.__nlAvInc||null);" +
            // 全部出局保留上一条:在任者还在 DOM 里就继续认它,不回退站立
            "if(!__avPick&&window.__nlAvInc){for(var i=0;i<__avCands.length;i++)" +
            "if(__avCands[i].id===window.__nlAvInc){__avPick=__avCands[i];__avPick.kept=1;break;}}" +
            "if(__avPick){av=__avPick.el;ar=__avPick.rect;window.__nlAvInc=__avPick.id;" +
            "window.__nlAvEls=__avCands.map(function(c){return c.el;});}}" +
            "var __avCandsLine=__avCands.slice(0,4).map(function(c){return (c.isVideo?'V':'I')+" +
            "' o='+c.effOpacity.toFixed(2)+(c.paused?' 停':'')+' g='+Math.round(c.geom);}).join(' | ');" +
            "var avTag=av?av.tagName:'';" +
            // 岛播本地原素材后,页面头像视频屏外直接暂停:旧写法每轮询还强制play,
            // 屏外WebView常年硬解480视频+canvas截图。卡片上屏(__nlCardVis)才恢复;
            // srcObject的通话轨不动,音频链不受影响。
            "try{if(Date.now()-(window.__nlVidAt||0)>10000||window.__nlCardVis!==window.__nlVidVis){" +
            "window.__nlVidAt=Date.now();window.__nlVidVis=window.__nlCardVis;" +
            "document.querySelectorAll('video').forEach(function(v){if(v.srcObject)return;" +
            // 胶囊头像不许碰:全暂停/全播放把 paused 信号和真实 currentTime
            // 一起抹平,「播放中优先」就是被这段亲手废掉的
            "if((window.__nlAvEls||[]).indexOf(v)>=0)return;" +
            "if(window.__nlCardVis){if(v.paused){var pv=v.play();if(pv&&pv.catch)pv.catch(function(){});}}else if(!v.paused)v.pause();});}}catch(e){}" +
            "var net=(window.__nlNet||[]).splice(0,50);" +
            "try{if(Date.now()-(window.__nlResAt||0)>60000){window.__nlResAt=Date.now();performance.getEntriesByType('resource').forEach(function(e){" +
            "if(/fetch|xmlhttprequest|img|websocket/.test(e.initiatorType))" +
            "net.push('res '+e.initiatorType+' '+window.__nlPat(e.name));});" +
            "performance.clearResourceTimings();}}catch(e){}" +
            "var avSrcPat='';try{if(av&&(av.currentSrc||av.src))avSrcPat=window.__nlPat(av.currentSrc||av.src);}catch(e){}" +
            "try{if(av&&av.tagName==='VIDEO'&&(av.currentSrc||av.src)&&(window.__nlAvSrc!==(av.currentSrc||av.src)||(window.__nlAvShaState==='failed'&&Date.now()-(window.__nlAvShaAt||0)>5000))){var __src=av.currentSrc||av.src;window.__nlAvSrc=__src;window.__nlAvSha='';window.__nlAvShaState='pending';window.__nlAvShaAt=Date.now();window.__nlAvCt=av.currentTime||0;" +
            "fetch(__src).then(function(r){return r.arrayBuffer();}).then(function(ab){return crypto.subtle.digest('SHA-256',ab).then(function(h){" +
            "var sha=Array.from(new Uint8Array(h)).map(function(b){return b.toString(16).padStart(2,'0');}).join('');" +
            "if(window.__nlAvSrc===__src){window.__nlAvSha=sha;window.__nlAvShaState='ok';}" +
            "try{window.NailongBridge.captionDiag('avatar-id sha='+sha.slice(0,16)+' bytes='+ab.byteLength+' ct='+(window.__nlAvCt||0).toFixed(2)+' srcHas light='+/light/i.test(__src)+' dark='+/dark/i.test(__src)+' white='+/white/i.test(__src)+' mp4='+/mp4/i.test(__src)+' blob='+( __src.indexOf('blob:')===0));}catch(e){}" +
            "});}).catch(function(e){if(window.__nlAvSrc===__src)window.__nlAvShaState='failed';});}}catch(e){}" +
            "var avInfo=av?(av.tagName+' rs='+(av.readyState||0)+' paused='+(!!av.paused)+' vw='+(av.videoWidth||av.naturalWidth||0)+' ct='+(av.currentTime||0).toFixed(1)):'none';" +
            // 通话钮同样缓存,但标签每轮重读(「上次错误」就是标签变的,缓存元素不能缓存标签)
            "var callInfo='';try{var __cb=window.__nlCallBtn;" +
            "var __labOf=function(e){return ((e.getAttribute('aria-label')||'')+' '+(e.title||'')+' '+txt(e)).trim();};" +
            "if(!(__cb&&__cb.isConnected&&vis(__cb)&&/通话|电话|call|voice/i.test(__labOf(__cb)))){__cb=null;window.__nlCallBtn=null;" +
            "var btns=document.querySelectorAll('button,a,[role=button]');" +
            "for(var i=0;i<btns.length;i++){var e=btns[i];if(!vis(e))continue;" +
            "if(/挂断|结束通话|end call|hang up/i.test(__labOf(e)))continue;" +
            "if(/通话|电话|call|voice/i.test(__labOf(e))){__cb=e;window.__nlCallBtn=e;break;}}}" +
            "if(__cb){var r=__cb.getBoundingClientRect();" +
            "callInfo=__cb.tagName+' label='+__labOf(__cb).slice(0,40)+' rect='+Math.round(r.left)+','+Math.round(r.top)+','+Math.round(r.width)+'x'+Math.round(r.height)+(__cb.disabled?' disabled':'');}" +
            "}catch(e){}" +
            "var inCall=inCallEarly;window.__nlInCall=inCallEarly;" + // 同一轮已扫过按钮,不扫第二遍
            "var bodyAll=(!nr&&document.body?document.body.innerText:'');" +
            "var body=bodyAll.slice(0,400);" +
            "var errPage=!nr&&bodyAll.length<1500&&(/This page is unavailable|ROUTER_[A-Z_]+|temporarily unavailable|Bad Gateway|Gateway Time|Service Unavailable|Internal Server Error/i.test(bodyAll.slice(0,1200))||(/^50[0-9]\\b/.test(bodyAll.trim())&&bodyAll.length<600)||(bodyAll.indexOf('Reload page')>=0&&bodyAll.length<600));" +
            "var login=/登录|sign in|log in/i.test(body)&&!nr;" +
            // 通话心跳实物:pc 连接状态、麦轨状态、可见性。本地 inCallNow
            // 不在里面,它正是被审的那个(僵尸通话 22:47 挂了、本地说到 22:54)
            "var __hb2={pcs:[],mic:[],vis:document.visibilityState,netOkAt:window.__nlNetOkAt||0};" +
            "try{(window.__nlPcs||[]).forEach(function(pc){__hb2.pcs.push(pc.connectionState+'/'+pc.iceConnectionState);});" +
            "(window.__nlMicTracks||[]).forEach(function(t){__hb2.mic.push(t.readyState+(t.muted?'/muted':'')+(t.enabled?'':'/off'));});}catch(e){}" +
            "return JSON.stringify({url:location.href,title:document.title,hb:__hb2," +
            "avSample:__avPick?{sha:(av&&av.tagName==='VIDEO'?(window.__nlAvSha||''):'') ," +
            "shaState:(av&&av.tagName==='VIDEO'?(window.__nlAvShaState||'pending'):'none')," +
            "effOpacity:__avPick.effOpacity,paused:__avPick.paused,kept:!!__avPick.kept," +
            "ctMs:Math.round((av.currentTime||0)*1000)," +
            "durMs:(av.duration&&isFinite(av.duration))?Math.round(av.duration*1000):0," +
            "cands:__avCandsLine}:null," +
            "name:name?txt(name):'',status:status,login:login,errPage:errPage,bodyLen:bodyAll.length,inCall:(inCall||inCallEarly),avBig:avBig,route:(window.__nlRoute||'none'),avTag:avTag,avSrcPat:avSrcPat,avSha:(window.__nlAvSha||''),avCt:(av&&av.currentTime?av.currentTime:0),net:net,callInfo:callInfo,avInfo:avInfo," +
            "rtcStats:(window.__nlRtcStats||''),audInfo:(window.__nlAudInfo||''),av:ar?[ar.left*dpr,ar.top*dpr,ar.right*dpr,ar.bottom*dpr]:null," +
            "nr:nr?[nr.left*dpr,nr.top*dpr,nr.right*dpr,nr.bottom*dpr]:null});" +
            "}catch(err){return JSON.stringify({err:String(err)});}})()"

        // 轮询脚本只解析一次（十四问卡顿）：JS 是几十 KB 的 IIFE，旧写法每 900ms
        // 把整串塞给 evaluateJavascript，Chromium 每轮重新解析一遍。现在首轮把
        // 函数挂在 window.__nlPollFn 上，之后每轮只发一句调用；页面重载后
        // __nlPollFn 没了会自动重新安装，钩子安装逻辑全在函数里、各自有防重标记。
        private const val JS_CALL =
            "(function(){return window.__nlPollFn?window.__nlPollFn():'__nlNeedInstall';})()"
        private val JS_INSTALL: String by lazy {
            "(function(){window.__nlPollFn=" + JS.removeSuffix("()") +
                ";return window.__nlPollFn();})()"
        }
    }
}
