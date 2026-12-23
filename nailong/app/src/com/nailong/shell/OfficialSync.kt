package com.nailong.shell

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import java.util.ArrayList

/**
 * 官网 1:1 直读同步（2026-12-20 用户要求：不要分析/猜状态，不要自造词，
 * 不要无限循环小动画；网页版动画直接映射到灵动岛）。
 *
 * 做法：无障碍节点树定位 Muse 胶囊（"Muse" 文字节点 + 其下方状态行），
 * 状态文字原样上岛；无障碍 takeScreenshot 只裁头像圆形区域的真实帧
 * （戴耳机敲笔记本等官网此刻动画），逐帧送岛图槽。整屏截图用完即弃，
 * 不保存、不上传。定位靠节点 bounds+文字，写死几何仅作头像兜底并注明。
 * Muse 不在前台：保留最后真实状态+最后一帧，本地词不覆盖（FocusNotif 守门）。
 */
class OfficialSync(private val svc: AccessibilityService) {
    private val main = Handler(Looper.getMainLooper())

    @Volatile
    private var running: Boolean = false

    @Volatile
    private var lastText: String = ""

    @Volatile
    private var museVisible: Boolean = false

    @Volatile
    private var lastScanLogAt: Long = 0

    @Volatile
    private var lastNodeScanAt: Long = 0

    @Volatile
    private var lastDiagAt: Long = 0

    @Volatile
    private var lastMuseSeenAt: Long = 0

    init {
        instance = this
    }

    fun start() {
        if (running) return
        running = true
        main.post(loop)
        Log.i(TAG, "official sync loop start sdk=" + Build.VERSION.SDK_INT)
    }

    fun stop() { running = false; main.removeCallbacks(loop) }

    private val loop = object : Runnable {
        override fun run() {
            if (!running) return
            try { tick() } catch (e: Exception) { Log.w(TAG, "tick", e) }
            main.postDelayed(this, if (museVisible) 700 else 1000) // 只读状态文字了,事件还会即时唤醒扫描
        }
    }

    /** 内容变化事件触发即时重扫文字（状态变化立即推，不等轮询）。 */
    fun onContentChanged(pkg: String?) {
        if (isMusePkg(pkg) || isBrowserPkg(pkg)) {
            val now = System.currentTimeMillis()
            if (now - lastNodeScanAt >= 200) main.post { try { scanNodes() } catch (ignored: Exception) {} }
        }
    }

    /**
     * 事件源直读（真因22:39：getWindows 只回 SystemUI 窗口、活动窗口是岛插件，
     * 轮询扫不到 Muse 窗口）。无障碍事件自带 source 节点，沿父链走到窗口根再扫，
     * 这条路不依赖窗口列表。source 由调用方传入，本方法负责回收整条链。
     */
    fun scanFromEvent(source: AccessibilityNodeInfo?, pkg: String) {
        if (source == null) return
        val now = System.currentTimeMillis()
        if (now - lastNodeScanAt < 250) { source.recycle(); return }
        lastNodeScanAt = now
        main.post {
            var top: AccessibilityNodeInfo = source
            try {
                for (i in 0 until 40) {
                    val parent: AccessibilityNodeInfo? = top.parent
                    if (parent == null) break
                    top.recycle()
                    top = parent
                }
                processRoot(top, pkg)
            } catch (e: Exception) {
                Log.w(TAG, "scanFromEvent", e)
                try { top.recycle() } catch (ignored: Exception) {}
            }
        }
    }

    private fun tick() {
        // 熄屏直接不干活(HyperIsland KeepIslandHook同款):岛看不见,截图/扫树纯烧电
        try { val pm = svc.getSystemService(android.content.Context.POWER_SERVICE) as android.os.PowerManager
            if (!pm.isInteractive) return } catch (ignored: Exception) {}
        val now = System.currentTimeMillis()
        // 可见时700ms不变(同步不降);不可见时无障碍事件(scanFromEvent)才是主线,
        // 轮询扫窗口树是纯Binder IPC浪费,降到4s兜底
        if (now - lastNodeScanAt >= if (museVisible) 700 else 4000) scanNodes()
        // 岛形象播本地原素材,不再无障碍整屏截图裁头像
    }

    private class Node(var text: String, var b: Rect, var cls: String)

    /** 扫节点：找 Muse 胶囊状态行 + 头像 bounds。读不到就如实记日志，不编造。 */
    private fun scanNodes() {
        lastNodeScanAt = System.currentTimeMillis()
        var root: AccessibilityNodeInfo? = null
        var pkg = ""
        try {
            root = svc.rootInActiveWindow
            if (root != null) pkg = root!!.packageName?.toString() ?: "null"
            if (System.currentTimeMillis() - lastDiagAt > 30000) {
                lastDiagAt = System.currentTimeMillis()
                val wp = StringBuilder()
                try {
                    for (w in svc.windows) {
                        val r: AccessibilityNodeInfo? = w.root
                        wp.append(if (r == null) "null" else r.packageName?.toString() ?: "null").append(',')
                        r?.recycle()
                    }
                } catch (e: Exception) { wp.append("err:").append(e.message) }
                Log.i(TAG, "diag rootPkg=" + pkg + " windows=" + wp + " visible=" + museVisible + " textLen=" + lastText.length)
            }
            if (!isMusePkg(pkg) && !isBrowserPkg(pkg)) {
                // 前台不是 Muse：看所有窗口里有没有 Muse（如小窗/分屏），有就直读它
                var found: AccessibilityNodeInfo? = null
                try {
                    for (w in svc.windows) {
                        val r: AccessibilityNodeInfo? = w.root
                        if (r == null) continue
                        val wpkg = r.packageName?.toString() ?: "null"
                        if (isMusePkg(wpkg) && found == null) { found = r; pkg = wpkg }
                        else r.recycle()
                    }
                } catch (ignored: Exception) {}
                if (found != null) { root?.recycle(); root = found }
                else {
                    root?.recycle()
                    if (museVisible) Log.i(TAG, "muse not visible, keep last official textLen=" + lastText.length)
                    museVisible = false
                    return
                }
            }
            processRoot(root!!, pkg); root = null
        } catch (e: Exception) {
            Log.w(TAG, "scanNodes", e)
            if (root != null) try { root!!.recycle() } catch (ignored: Exception) {}
        }
    }

    /** 从窗口根节点扫胶囊（轮询与事件源共用）。负责回收 root。 */
    private fun processRoot(rootIn: AccessibilityNodeInfo, pkg: String) {
        var root: AccessibilityNodeInfo? = rootIn
        try {
            val dm: DisplayMetrics = svc.resources.displayMetrics
            val W = dm.widthPixels; val H = dm.heightPixels
            val nodes: MutableList<Node> = ArrayList()
            collectTop(root, nodes, 0, W, H)
            root!!.recycle(); root = null

            // 浏览器里必须确认是 muse 页面（有 muse.ai / 主账号字样），防读错站
            if (isBrowserPkg(pkg)) {
                var ok = false
                for (n in nodes) if (n.text.contains("muse.ai") || n.text.contains("主账号")) { ok = true; break }
                if (!ok) { museVisible = false; return }
            }

            var muse: Node? = null
            for (n in nodes) {
                if ("Muse" != n.text && "奶龙" != n.text) continue
                if (n.b.top > H * 0.38f) continue
                val cx = n.b.centerX()
                if (cx < W * 0.30f || cx > W * 0.70f) continue
                if (muse == null || n.b.top < muse!!.b.top) muse = n
            }
            val now = System.currentTimeMillis()
            if (muse == null) {
                if (now - lastScanLogAt > 5000) {
                    lastScanLogAt = now
Log.w(TAG, "capsule Muse node NOT found pkg=" + pkg + " nodes=" + nodes.size +
                        " withText=" + nodes.count { it.text.isNotEmpty() } + " (正文不进日志)")
                }
                museVisible = false
                return
            }
            // 状态行：Muse 名字下方近距离、居中、短文本，原样取（只去掉 ✨ 图标前缀）
            var status: Node? = null; var bestScore = Int.MAX_VALUE
            for (n in nodes) {
                val t = clean(n.text)
                if (t.isEmpty() || "Muse" == t || "奶龙" == t) continue
                if (t.length < 2 || t.length > 26) continue
                if (t.endsWith("。") || t.endsWith("！") || t.endsWith("？") || t.contains("。")) continue // 说话句不是状态
                if (t.contains("主账号") || t.contains("muse.ai")) continue
                if (n.b.height() > H * 0.045f || n.b.width() > W * 0.80f) continue
                val dy = n.b.top - muse!!.b.centerY()
                if (dy < -10 || dy > H * 0.10f) continue
                val dx = Math.abs(n.b.centerX() - muse!!.b.centerX())
                if (dx > W * 0.20f) continue
                val score = Math.abs(dy - (H * 0.022f).toInt()) + dx / 2
                if (score < bestScore) { bestScore = score; status = n }
            }
            val text = if (status != null) clean(status!!.text) else "Muse"
            museVisible = true
            lastMuseSeenAt = System.currentTimeMillis()
            if (text != lastText) {
                Log.i(TAG, "official textLen=" + text.length + " muse=" + muse!!.b
                        + " status=" + (if (status == null) "none" else status!!.b.toString()))
                lastText = text
                FocusNotif.postOfficial(svc, text, null)
            } else if (now - lastScanLogAt > 10000) {
                lastScanLogAt = now
                Log.i(TAG, "official steady textLen=" + text.length)
            }
        } catch (e: Exception) {
            Log.w(TAG, "processRoot", e)
            if (root != null) try { root!!.recycle() } catch (ignored: Exception) {}
        }
    }

    /** 只收集屏幕上半部节点（胶囊区），限量防 WebView 大树拖慢。 */
    private fun collectTop(n: AccessibilityNodeInfo?, out: MutableList<Node>, depth: Int, W: Int, H: Int) {
        if (n == null || depth > 30 || out.size >= 900) return
        val b = Rect()
        try { n.getBoundsInScreen(b) } catch (ignored: Exception) {}
        if (b.top <= H * 0.55f && b.width() > 0 && b.height() > 0) {
            var tx: CharSequence? = n.text
            if (tx == null || tx.length == 0) tx = n.contentDescription
            val t = tx?.toString()?.trim() ?: ""
            val cls: CharSequence? = n.className
            out.add(Node(t, Rect(b), cls?.toString() ?: ""))
        }
        for (i in 0 until n.childCount) {
            val c: AccessibilityNodeInfo? = n.getChild(i)
            if (c != null) { collectTop(c, out, depth + 1, W, H); c.recycle() }
            if (out.size >= 900) return
        }
    }

    companion object {
        private const val TAG = "NailongOfficial"
        private val MUSE_PKGS = arrayOf("com.muse.workspace.mobile")
        private val BROWSER_PKGS = arrayOf(
                "com.android.chrome", "com.miui.browser", "org.mozilla.firefox",
                "com.microsoft.emmx", "com.opera.browser", "com.brave.browser")

        @Volatile
        private var instance: OfficialSync? = null

        /** LSPosed hook 从 Muse 进程 DOM 直读回传：状态文字原样 + 头像屏幕位置。 */
        @JvmStatic
        fun onHookData(ctx: android.content.Context, text: String?, avatar: Rect?) {
            val self = instance
            var t = clean(text ?: "")
            if (t.isEmpty()) t = "Muse"
            if (self != null) {
                self.museVisible = true
                self.lastMuseSeenAt = System.currentTimeMillis()
                if (t != self.lastText) {
                    Log.i(TAG, "hook official textLen=" + t.length + " avatar=" + avatar)
                    self.lastText = t
                }
            }
            FocusNotif.postOfficial(ctx, t, null)
        }

        @JvmStatic
        fun isMusePkg(p: String?): Boolean {
            for (x in MUSE_PKGS) if (x == p) return true
            return false
        }

        @JvmStatic
        fun isBrowserPkg(p: String?): Boolean {
            for (x in BROWSER_PKGS) if (x == p) return true
            return false
        }

        private fun clean(t: String?): String {
            if (t == null) return ""
            var s = t.trim()
            // 去掉状态行前的 ✨/星形图标字符，文字本身原样保留不改写
            while (s.isNotEmpty() && "✨⭐🌟·• ".indexOf(s[0]) >= 0) s = s.substring(1).trim()
            return s
        }
    }
}
