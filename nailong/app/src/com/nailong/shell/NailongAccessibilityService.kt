package com.nailong.shell
import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * 奶龙窗口感知：无障碍窗口事件识别当前前台应用/窗口内容，岛展开态显示。
 *
 * 2026-12-21 十四问改了两件事。扫树挪出主线程：窗口事件回调跑在主
 * 线程上，旧版当场递归整棵树，QQ 这种大树一扫就是几百毫秒的 IPC，
 * 长按页卡顿有它一份；现在事件只登记包名，摘要在后台单线程里抓，
 * 同一包名的重复事件合并。日志堵正文：旧版把当前窗口文字和 scanNow
 * 的结果整段写进 logcat（底稿点了名），现在只记包名和条数，文字只
 * 活在内存里给岛显示。完整的带坐标树和诊断探针在 TreeDiag，
 * 这里的 collect 只做岛要的那句短摘要。
 */
class NailongAccessibilityService : AccessibilityService() {
    private var lastPostAt = 0L
    private var lastKey = ""
    private var officialSync: OfficialSync? = null
    private var overlay: IslandOverlay? = null
    private var bgGlow: BackgroundGlow? = null
    // 扫树专用后台线程：AccessibilityNodeInfo 的每一步都是 IPC，
    // 绝不许再回到主线程。单线程天然串行，重复事件靠 pendingPkg 合并。
    private val scanIo = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "nailong-a11y-scan").apply { isDaemon = true }
    }
    @Volatile private var pendingPkg: String? = null
    @Volatile private var scanQueued = false

    override fun onServiceConnected() {
        instance = this
        try {
            val info = serviceInfo
            Log.i(TAG, "serviceInfo flags=" + info.flags + " caps=" + info.capabilities + " events=" + info.eventTypes)
            info.flags = info.flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                    AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
            info.eventTypes = info.eventTypes or AccessibilityEvent.TYPE_WINDOWS_CHANGED or
                    AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED
            serviceInfo = info
        } catch (e: Exception) { Log.w(TAG, "setServiceInfo", e) }
        Log.i(TAG, "奶龙无障碍已开启，窗口感知开")
        officialSync = OfficialSync(this).also { it.start() }
        // 只显示一个岛：下面圆形自绘岛（放大）。上面系统超级岛已停发，
        // 不重复显示（23:08 用户定）。
        if (LockGate.isKeyguardShowing(this)) IslandGate.setLockHidden(true, "无障碍连接时已锁屏")
        overlay = IslandOverlay(this)
        FocusNotif.officialListener = Runnable { overlay?.show(); overlay?.update() }
        overlay?.show()
        bgGlow = BackgroundGlow(this).also { it.start() }
        KeepAlive.startGuard(this, ShellService.ACTION_START)
        // 控件树/送达诊断探针的触发口（TreeDiag），只记计数和标签
        TreeDiag.registerProbeReceiver(this)
        TreeDiag.logEnv(this, "a11y-connected")
    }

    override fun onAccessibilityEvent(e: AccessibilityEvent?) {
        if (e == null || e.packageName == null) return
        val t = e.eventType
        if (t == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
            // 键盘起落只在这类事件里露面；读窗口表认 IME 高度（ImeWatch）
            try {
                val dm = resources.displayMetrics
                // s180:maximumWindowMetrics在无障碍上下文少算导航栏截,
                // IME真高被低估约65px,网页底部按钮只露半截。用物理真屏高。
                val realH = try {
                    val wm = getSystemService(android.view.WindowManager::class.java)
                    val p = android.graphics.Point()
                    @Suppress("DEPRECATION") wm?.defaultDisplay?.getRealSize(p)
                    if (p.y > 0) p.y else dm.heightPixels
                } catch (ignored: Exception) { dm.heightPixels }
                ImeWatch.update(windows ?: emptyList(), realH)
            } catch (ignored: Exception) {}
            return
        }
        if (t != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
                t != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) return
        val pkg = e.packageName.toString()
        if (pkg == "com.android.settings")
            lastSettingsForegroundAt = System.currentTimeMillis()
        val os = officialSync
        if (os != null && (OfficialSync.isMusePkg(pkg) || OfficialSync.isBrowserPkg(pkg))) {
            try { os.scanFromEvent(e.source, pkg) } catch (ignored: Exception) {}
        }
        KeepAlive.ensureGuard(this, "无障碍事件")
        if (pkg == packageName || pkg == "com.android.systemui") return
        val now = SystemClock.uptimeMillis()
        val pkgChanged = pkg != curApp
        if (!pkgChanged && now - lastPostAt < 15000) return
        lastPostAt = now
        // 事件到此为止：登记包名就走，扫树在后台。窗口内容变化事件
        // 一秒能来几十个，主线程多待一毫秒都是卡顿。
        pendingPkg = pkg
        if (scanQueued) return
        scanQueued = true
        scanIo.execute {
            scanQueued = false
            val target = pendingPkg ?: return@execute
            pendingPkg = null
            val t0 = SystemClock.uptimeMillis()
            var label = target
            try {
                val ai = packageManager.getApplicationInfo(target, 0)
                label = packageManager.getApplicationLabel(ai).toString()
            } catch (ignored: Exception) {}
            val texts = ArrayList<String>()
            try {
                val root = rootInActiveWindow
                if (root != null) {
                    // 后台抓的时候前台可能已经换了，包名对不上就别记错账
                    if (root.packageName?.toString() == target) collect(root, texts, 0)
                    root.recycle()
                }
            } catch (ignored: Exception) {}
            val sb = StringBuilder()
            for (x in texts) {
                if (sb.isNotEmpty()) sb.append(" · ")
                sb.append(x)
                if (sb.length > 80) break
            }
            curApp = target
            curWindowText = sb.toString()
            val key = target + "|" + texts.size
            if (key != lastKey) {
                lastKey = key
                // 只记包名和条数。窗口文字是用户屏幕上的东西，不进日志。
                RunLog.i("控件树", "前台窗口变了 | app=" + label + " pkg=" + target +
                    " 摘要文字=" + texts.size + "条 扫树=" +
                    (SystemClock.uptimeMillis() - t0) + "ms(后台)")
            }
        }
    }

    private fun collect(n: AccessibilityNodeInfo?, out: MutableList<String>, depth: Int) =
            collect(n, out, depth, 12)

    private fun collect(n: AccessibilityNodeInfo?, out: MutableList<String>, depth: Int, limit: Int) {
        // 深度 14 是旧数，QQ 的层级比这深得多，摘要常常只剩标题栏。
        // 后台线程里走到 40 也不怕，条数上限还卡着。
        if (n == null || depth > 40 || out.size >= limit) return
        if (n.isPassword) return
        var tx = n.text
        if (tx == null || tx.isEmpty()) tx = n.contentDescription
        if (tx != null) {
            val x = tx.toString().trim()
            if (x.length in 2..60 && !out.contains(x)) out.add(x)
        }
        for (i in 0 until n.childCount) {
            val c = n.getChild(i)
            if (c != null) { collect(c, out, depth + 1, limit); c.recycle() }
            if (out.size >= limit) return
        }
    }

    override fun onUnbind(intent: Intent?): Boolean {
        bgGlow?.stop(); bgGlow = null
        // 先查名单分清「被摘」和普通解绑，再拆窗。instance 必须清：
        // 旧版没清，islandCanCatch 在服务没了之后照样说岛能接住
        // HyperOS 不给第三方应用读这个 key（23:16 实锤），读不到就
        // 明说读不到，别拿假空断言「被摘了」。自检那边有硬闸，
        // 读不到名单它一个字都不写，修名单归 root 看门狗。
        val raw = try {
            android.provider.Settings.Secure.getString(contentResolver,
                android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
        } catch (e: Exception) { null }
        val trustworthy = AccessibilityList.trustworthy(raw)
        val listed = trustworthy && AccessibilityList.containsMe(raw)
        RunLog.w("系统", when {
            !trustworthy -> "无障碍解绑了，名单我读不到，分不清是被摘还是普通解绑，岛跟着没了"
            listed -> "无障碍解绑了，但名单里还有我"
            else -> "无障碍被从名单里摘掉了（系统清理或你关的），岛跟着没了，自检会按冷却规矩补"
        })
        instance = null
        officialSync?.stop()
        overlay?.hide()
        FocusNotif.officialListener = null
        if (!listed) SelfHeal.ensureAll(this, "无障碍解绑")
        return super.onUnbind(intent)
    }

    override fun onInterrupt() {}

    companion object {
        private const val TAG = "NailongA11y"
        @JvmField @Volatile var curApp: String = ""
        /** s252：系统设置页最近在前台的时刻。助理两键整齐改指别家
         *  且设置页刚在前台，才判用户亲手改、让行不抢；后台被抢
         *  没有这个证据。 */
        @JvmField @Volatile var lastSettingsForegroundAt: Long = 0L
        fun settingsRecentlyForeground(now: Long): Boolean =
            curApp == "com.android.settings" ||
                (lastSettingsForegroundAt > 0 && now - lastSettingsForegroundAt < 60_000L)
        @JvmField @Volatile var curWindowText: String = ""
        @JvmField @Volatile var instance: NailongAccessibilityService? = null

        /**
         * 按钮触发的窗口摘要。旧版在调用线程（多半是主线程）上同步扫
         * 整棵树，还把结果整段写进日志。现在读 TreeDiag 最近的无障碍
         * 快照，同时在后台触发一次刷新；没有快照就先给已知的前台应用，
         * 不为了这一句话卡住界面。现在没有调用方，留着给日志页/调试用。
         */
        @JvmStatic fun scanNow(ctx: Context): String {
            val svc = instance ?: return "无障碍未连接，暂时扫不到窗口。"
            TreeDiag.captureA11y("a11y-cache", "scanNow") { tree ->
                if (tree != null) {
                    curApp = tree.pkg
                    curWindowText = tree.nodes.take(6).joinToString(" · ") { it.text.take(24) }
                }
            }
            val tree = TreeDiag.lastA11y
            val pkg = tree?.pkg?.ifEmpty { curApp } ?: curApp
            if (pkg.isEmpty()) return "还在扫当前窗口，过一秒再看。"
            var label = pkg
            try {
                val ai = svc.packageManager.getApplicationInfo(pkg, 0)
                label = svc.packageManager.getApplicationLabel(ai).toString()
            } catch (ignored: Exception) {}
            val summary = if (tree != null && tree.nodes.isNotEmpty())
                tree.nodes.take(6).joinToString(" · ") { it.text.take(24) } else curWindowText
            RunLog.i("控件树", "scanNow | pkg=" + pkg +
                " 节点=" + (tree?.nodes?.size ?: -1) + " 来源=" + (tree?.source ?: "缓存"))
            return "当前窗口：" + label + if (summary.isEmpty()) "，没有可读文字" else " · " + summary
        }
    }
}
