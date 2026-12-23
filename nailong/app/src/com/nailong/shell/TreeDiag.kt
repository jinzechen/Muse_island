package com.nailong.shell

import android.view.accessibility.AccessibilityWindowInfo
import android.app.assist.AssistStructure
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Rect
import android.os.Build
import android.provider.Settings
import android.text.InputType
import android.view.accessibility.AccessibilityNodeInfo
import java.util.concurrent.Executors

/**
 * 控件树的诊断探针和两条读树路（2026-12-21 十四问，见
 * 长按页/隐身三题-2026-12-21/底稿-控件树.md）。
 *
 * 先说清边界：**这一版定不了真因，它是用来定因的。** 旧日志的
 * `rawNodes=0` 记的是过滤后剩下的文字数，系统到底给了多少节点、
 * 根有几个孩子、文字是不是在 24 层以下，全都没记，所以「系统没给
 * 树」和「给了但被我们过滤光了」一直分不开。这里把两个优先假设
 * 需要的证据一次记全：
 *
 *  - 假设一，Android 17 的屏幕内容标志和权限没带。环境行记 SDK、
 *    targetSdk、两个 assist 开关、新权限在真机上到底存不存在/授没授、
 *    `canReadScreenContext()` 反射读不读得到、上次 showSession 的
 *    flags。标志 256 和权限声明在交接的补丁里（那两个文件不归我），
 *    带上之后同一页跑几轮比 visited，就能坐实或排除。
 *  - 假设二，透明跳板让系统抓到奶龙自己，后来者还会覆盖。每轮每次
 *    回调都记序号、时刻、包名、跳板是不是刚参与过；自家包名直接
 *    忽略、绝不覆盖，空结果也不许盖掉本轮已经读到的真数据。
 *
 * 能修的过滤问题这版直接修了，不等真机：深度 24 提到 60、visited 和
 * 文字数分开数、零尺寸的可见文字借父节点的矩形（Compose 语义节点常
 * 这样，旧版一律扔）、密码框和敏感节点跳过、`isAssistBlocked` 记下来、
 * 无障碍那条补上窗口枚举和坐标。扫树全在后台线程，唤醒路径不等它。
 *
 * 无障碍快照是兜底不是主力：唤醒前先抓一份（会话窗口压顶之后这台
 * 机器的窗口枚举翻过车），assist 空了才用它，并且来源标明
 * `assist / a11y-preshow / a11y-cache`，不混成一份说不清出处的数据。
 * 日志只记包名、类名、计数和耗时，屏幕文字一个字不进。
 *
 * 思路参考 Sovervox、Jarvis（都是 GPL-3.0，只学思路、代码自己写），
 * 密码框过滤参考 Allfather（MIT）。
 */
object TreeDiag {

    data class Tree(
        val pkg: String,
        val nodes: List<AssistCapture.Node>,
        val source: String,           // assist / a11y-preshow / a11y-cache / a11y-probe
        val at: Long,
        val visited: Int,
        val report: String,           // 一行诊断摘要，已经进过日志，留着给探针对比
        val topPkg: String = ""       // 扫树时最上层的应用（含自家），捕获对账靠它
    )

    private const val MAX_DEPTH = 60
    private const val MAX_VISITED = 20000
    private const val MAX_TEXT = 1200

    private val io = Executors.newSingleThreadExecutor { r ->
        Thread(r, "nailong-treediag").apply { isDaemon = true }
    }

    /** 上次 showSession 的 flags，唤醒补丁里写进来，环境行要读它。 */
    @Volatile var lastShowFlags = -1
    @Volatile var lastShowAt = 0L
    /** 跳板上次触发的时刻，分清「抓到自己」那几轮跳板在不在场。 */
    @Volatile var trampolineAt = 0L
    @Volatile var lastA11y: Tree? = null
        private set
    @Volatile var lastAssist: Tree? = null
        private set

    private var structureSeq = 0
    private val probeRounds = HashMap<String, Int>()
    private var receiverOn = false

    private class Counters {
        var visited = 0; var text = 0; var kept = 0
        var invisibleText = 0; var zeroRectText = 0; var rectInherited = 0
        var password = 0; var blocked = 0; var depthMax = 0
        var deeperThan24 = 0; var truncated = 0; var offscreen = 0
        val classes = HashMap<String, Int>()
        fun topClasses(): String = classes.entries.sortedByDescending { it.value }
            .take(6).joinToString(",") { it.key.substringAfterLast('.') + ":" + it.value }
    }

    // ---------- AssistStructure ----------

    /**
     * 读一轮 assist 结构，后台扫、回调给结果。自家包名和空结构回调
     * null，调用方保留本轮已有的数据；真包名哪怕一个字没读到也回调
     * 空树，因为「包名对、文字空」本身就是诊断结论的一半。
     */
    fun onStructure(ctx: Context, st: AssistStructure?, index: Int = -1,
                    count: Int = -1, focused: Boolean = false, cb: (Tree?) -> Unit) {
        val seq = synchronized(this) { ++structureSeq }
        val arrivedAt = System.currentTimeMillis()
        if (st == null) {
            RunLog.w("控件树", "assist 回调来了但结构是空的 | seq=" + seq +
                " index=" + index + "/" + count + " focused=" + focused)
            cb(null); return
        }
        io.execute {
            val t0 = System.currentTimeMillis()
            try {
                val pkg = st.activityComponent?.packageName ?: ""
                val sinceShow = if (lastShowAt > 0) arrivedAt - lastShowAt else -1
                val tramp = if (trampolineAt > 0) arrivedAt - trampolineAt else -1
                if (pkg == ctx.packageName) {
                    // 假设二的现场：记全了再忽略，跳板在不在场看 trampolineMs
                    RunLog.w("控件树", "assist 抓到奶龙自己，忽略，没覆盖已有数据 | seq=" + seq +
                        " windows=" + st.windowNodeCount + " index=" + index + "/" + count +
                        " focused=" + focused + " 距show=" + sinceShow + "ms 跳板=" +
                        (if (tramp in 0..5000) tramp.toString() + "ms前" else "没参与"))
                    cb(null); return@execute
                }
                val c = Counters()
                val out = ArrayList<AssistCapture.Node>()
                val roots = StringBuilder()
                for (w in 0 until st.windowNodeCount) {
                    val win = st.getWindowNodeAt(w) ?: continue
                    val root = win.rootViewNode
                    if (roots.isNotEmpty()) roots.append(',')
                    if (root == null) { roots.append("null-root"); continue }
                    roots.append((root.className ?: "?").substringAfterLast('.'))
                        .append('/').append(root.childCount)
                        .append('/').append(win.width).append('x').append(win.height)
                        .append(if (root.isAssistBlocked) "/blocked" else "")
                    walkAssist(root, win.left, win.top, 0, null, out, c)
                }
                val nodes = dedup(out)
                c.kept = nodes.size
                val ms = System.currentTimeMillis() - t0
                val report = "pkg=" + pkg + " windows=" + st.windowNodeCount +
                    " roots=[" + roots + "] visited=" + c.visited +
                    " 有文字=" + c.text + " 留下=" + c.kept +
                    " 不可见文字=" + c.invisibleText + " 零尺寸文字=" + c.zeroRectText +
                    " 借父矩形=" + c.rectInherited + " 密码框=" + c.password +
                    " blocked=" + c.blocked + " 最深=" + c.depthMax +
                    " 24层以下=" + c.deeperThan24 + " 截断=" + c.truncated +
                    " 类=" + c.topClasses()
                RunLog.i("控件树", (if (nodes.isEmpty()) "assist 包名对了但一个字没留下"
                    else "assist 读到控件文字了") + " | seq=" + seq + " " + report +
                    " index=" + index + "/" + count + " focused=" + focused +
                    " 距show=" + sinceShow + "ms 跳板=" +
                    (if (tramp in 0..5000) tramp.toString() + "ms前" else "没参与") +
                    " 扫树=" + ms + "ms")
                val tree = Tree(pkg, nodes, "assist", arrivedAt, c.visited, report)
                lastAssist = tree
                cb(tree)
            } catch (e: Exception) {
                RunLog.w("控件树", "assist 结构解析失败 | seq=" + seq + " " + e.javaClass.simpleName)
                cb(null)
            }
        }
    }

    private fun walkAssist(n: AssistStructure.ViewNode, ox: Int, oy: Int, depth: Int,
                           parentRect: Rect?, out: ArrayList<AssistCapture.Node>, c: Counters) {
        if (c.visited >= MAX_VISITED) { c.truncated++; return }
        if (depth > MAX_DEPTH) { c.truncated++; return }
        c.visited++
        if (depth > c.depthMax) c.depthMax = depth
        if (depth > 24) c.deeperThan24++
        val cls = n.className ?: "?"
        c.classes[cls] = (c.classes[cls] ?: 0) + 1
        if (n.isAssistBlocked) { c.blocked++; return }   // 安全窗口的空壳，记下就走
        val x = ox + n.left; val y = oy + n.top
        val own = if (n.width > 0 && n.height > 0) Rect(x, y, x + n.width, y + n.height) else null
        if (isPasswordInput(n.inputType)) {
            c.password++                                  // 密码框只数个数，文字一眼不看
        } else {
            val text = (n.text?.toString()?.trim().takeIf { !it.isNullOrEmpty() }
                ?: n.contentDescription?.toString()?.trim().takeIf { !it.isNullOrEmpty() }
                ?: n.hint?.trim().takeIf { !it.isNullOrEmpty() } ?: "")
            if (text.isNotEmpty()) {
                c.text++
                when {
                    n.visibility != 0 -> c.invisibleText++
                    own != null -> if (out.size < MAX_TEXT)
                        out.add(AssistCapture.Node(text.take(200), own, n.isClickable))
                    parentRect != null -> {
                        // 零尺寸的可见文字旧版一律扔，Compose 语义节点常长这样。
                        // 借父矩形留下来，坐标是父级的，诊断里单独计数。
                        c.zeroRectText++; c.rectInherited++
                        if (out.size < MAX_TEXT)
                            out.add(AssistCapture.Node(text.take(200), Rect(parentRect), n.isClickable))
                    }
                    else -> c.zeroRectText++
                }
            }
        }
        val cx = x - n.scrollX; val cy = y - n.scrollY
        for (i in 0 until n.childCount) {
            val child = n.getChildAt(i) ?: continue
            walkAssist(child, cx, cy, depth + 1, own ?: parentRect, out, c)
        }
    }

    private fun isPasswordInput(inputType: Int): Boolean {
        val cls = inputType and InputType.TYPE_MASK_CLASS
        val variation = inputType and InputType.TYPE_MASK_VARIATION
        return (cls == InputType.TYPE_CLASS_TEXT &&
            (variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD)) ||
            (cls == InputType.TYPE_CLASS_NUMBER &&
                variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD)
    }

    // ---------- 无障碍快照 ----------

    /**
     * 唤醒前抓一份无障碍树。不等它抓完才唤醒——立刻在后台开抓，
     * 会话窗口起来之后窗口枚举还能不能看见底下的应用，日志里的
     * 窗口表会如实说。耗时记下来，太慢的话下一版再收紧时机。
     */
    fun snapshotBeforeShow(why: String) {
        captureA11y("a11y-preshow", why) { }
    }

    fun freshA11y(maxAgeMs: Long = 8000): Tree? =
        lastA11y?.takeIf { System.currentTimeMillis() - it.at <= maxAgeMs && it.nodes.isNotEmpty() }

    /** 截图前先问一句最上层是哪个应用。跟扫树同一条后台线程，时序不乱。 */
    fun topAppPkg(cb: (String) -> Unit) {
        io.execute {
            val svc = NailongAccessibilityService.instance
            cb(if (svc == null) "" else try { topAppOf(svc) } catch (e: Exception) { "" })
        }
    }

    /** 最上层的应用窗口，自家也算。系统界面不算应用，悬浮窗/会话窗类型不对也进不来。 */
    private fun topAppOf(svc: NailongAccessibilityService): String {
        var best = ""; var bestScore = -1
        for (w in try { svc.windows } catch (e: Exception) { emptyList() }) {
            if (w.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
            val root = try { w.root } catch (e: Exception) { null } ?: continue
            val pkg = root.packageName?.toString() ?: ""
            root.recycle()
            if (pkg.isEmpty() || pkg == "com.android.systemui" || pkg == "miui.systemui.plugin") continue
            val score = (if (w.isActive) 1000 else 0) + (if (w.isFocused) 500 else 0) + w.layer
            if (score > bestScore) { bestScore = score; best = pkg }
        }
        return best
    }

    /**
     * [forCapture] 是捕获对账那条路：最上层是自家页面时直接回一份空树
     * 带 topPkg，绝不退而求其次选底下别的 App——s7 就是那么串的。
     * 诊断和唤醒兜底不带这个旗，行为跟以前一样。
     */
    fun captureA11y(source: String, why: String, forCapture: Boolean = false,
                    cb: (Tree?) -> Unit) {
        io.execute {
            val t0 = System.currentTimeMillis()
            val svc = NailongAccessibilityService.instance
            if (svc == null) {
                RunLog.w("控件树", "无障碍没连接，抓不了兜底树 | 原因=" + why)
                cb(null); return@execute
            }
            try {
                // 先把窗口表记全：这台机器在悬浮窗压顶时 getWindows 翻过车，
                // 枚举里到底有谁，是判断兜底靠不靠谱的第一份证据
                val topPkg = try { topAppOf(svc) } catch (e: Exception) { "" }
                // 自家在最上层就读自家的窗;窗口表认不出最上层、但 App 页
                // 报到说主页/日志在场,也按自家算(s13 就是这么丢的)
                val ownTop = forCapture && (topPkg == svc.packageName ||
                    Surface.machine.appPage != AppPage.NONE)   // 在场即否决票,不等窗口表认不出
                val windows = try { svc.windows } catch (e: Exception) { emptyList() }
                val table = StringBuilder()
                var best: AccessibilityNodeInfo? = null
                var bestScore = -1
                for (w in windows) {
                    val root = try { w.root } catch (e: Exception) { null }
                    val pkg = root?.packageName?.toString() ?: "-"
                    val bounds = Rect(); try { w.getBoundsInScreen(bounds) } catch (e: Exception) {}
                    if (table.isNotEmpty()) table.append(' ')
                    table.append(pkg.substringAfterLast('.'))
                        .append("/t").append(w.type).append("/L").append(w.layer)
                        .append(if (w.isActive) "/active" else "")
                        .append(if (w.isFocused) "/focused" else "")
                        .append('/').append(bounds.width()).append('x').append(bounds.height())
                        .append("/kids").append(root?.childCount ?: -1)
                    val usable = root != null && w.type == AccessibilityWindowInfo.TYPE_APPLICATION &&
                        (if (ownTop) pkg == svc.packageName else pkg != svc.packageName) &&
                        pkg != "com.android.systemui" && pkg != "miui.systemui.plugin"
                    if (usable) {
                        val score = (if (w.isActive) 1000 else 0) + (if (w.isFocused) 500 else 0) + w.layer
                        if (score > bestScore) { best?.recycle(); best = root; bestScore = score }
                        else root?.recycle()
                    } else root?.recycle()
                }
                if (best == null) {
                    // 枚举里没有应用窗口，再试活动窗口，两个都空就如实记
                    val active = try { svc.rootInActiveWindow } catch (e: Exception) { null }
                    val pkg = active?.packageName?.toString() ?: ""
                    if (active != null && (if (ownTop) pkg == svc.packageName else pkg != svc.packageName) &&
                        pkg != "com.android.systemui" && pkg != "miui.systemui.plugin") best = active
                    else active?.recycle()
                }
                RunLog.i("控件树", "无障碍窗口表 | 原因=" + why + " 窗口=" + windows.size +
                    " [" + table + "] 最上层=" + topPkg.ifEmpty { "无" } +
                    " 选中=" + (best?.packageName ?: "无"))
                if (best == null) {
                    // 捕获那条路把 topPkg 带回去，对账才分得清「没树」和「认不出这屏」
                    cb(if (forCapture) Tree(if (ownTop) svc.packageName else "", emptyList(),
                        source, t0, 0, "no-window", if (ownTop) svc.packageName else topPkg) else null)
                    return@execute
                }
                val pkg = best.packageName?.toString() ?: ""
                val dm = svc.resources.displayMetrics
                val screen = Rect(0, 0, dm.widthPixels, dm.heightPixels)
                val c = Counters()
                val out = ArrayList<AssistCapture.Node>()
                walkA11y(best, 0, screen, out, c)
                best.recycle()
                val nodes = dedup(out)
                c.kept = nodes.size
                val ms = System.currentTimeMillis() - t0
                val report = "pkg=" + pkg + " visited=" + c.visited +
                    " 有文字=" + c.text + " 留下=" + c.kept +
                    " 不可见文字=" + c.invisibleText + " 零尺寸文字=" + c.zeroRectText +
                    " 屏外=" + c.offscreen + " 密码框=" + c.password +
                    " 最深=" + c.depthMax + " 24层以下=" + c.deeperThan24 +
                    " 截断=" + c.truncated + " 类=" + c.topClasses()
                RunLog.i("控件树", "无障碍树抓完了 | 来源=" + source + " 原因=" + why +
                    " " + report + " 扫树=" + ms + "ms")
                val tree = Tree(pkg, nodes, source, t0, c.visited, report, if (ownTop) svc.packageName else topPkg)
                if (source != "a11y-probe" || lastA11y == null) lastA11y = tree
                cb(tree)
            } catch (e: Exception) {
                RunLog.w("控件树", "无障碍扫树失败 | 原因=" + why + " " + e.javaClass.simpleName)
                cb(null)
            }
        }
    }

    private fun walkA11y(n: AccessibilityNodeInfo, depth: Int, screen: Rect,
                         out: ArrayList<AssistCapture.Node>, c: Counters) {
        if (c.visited >= MAX_VISITED) { c.truncated++; return }
        if (depth > MAX_DEPTH) { c.truncated++; return }
        c.visited++
        if (depth > c.depthMax) c.depthMax = depth
        if (depth > 24) c.deeperThan24++
        val cls = n.className?.toString() ?: "?"
        c.classes[cls] = (c.classes[cls] ?: 0) + 1
        val sensitive = Build.VERSION.SDK_INT >= 34 &&
            try { n.isAccessibilityDataSensitive } catch (e: Exception) { false }
        if (n.isPassword || sensitive) {
            c.password++                                  // 兜底读屏权限比 assist 大，红线收得更紧
        } else {
            val text = (n.text?.toString()?.trim().takeIf { !it.isNullOrEmpty() }
                ?: n.contentDescription?.toString()?.trim().takeIf { !it.isNullOrEmpty() }
                ?: (if (Build.VERSION.SDK_INT >= 26)
                    n.hintText?.toString()?.trim().takeIf { !it.isNullOrEmpty() } else null)
                ?: "")
            if (text.isNotEmpty()) {
                c.text++
                val r = Rect(); n.getBoundsInScreen(r)
                when {
                    !n.isVisibleToUser -> c.invisibleText++
                    r.width() <= 0 || r.height() <= 0 -> c.zeroRectText++
                    !Rect.intersects(r, screen) -> c.offscreen++
                    else -> if (out.size < MAX_TEXT)
                        out.add(AssistCapture.Node(text.take(200), r, n.isClickable))
                }
            }
        }
        for (i in 0 until n.childCount) {
            val child = try { n.getChild(i) } catch (e: Exception) { null } ?: continue
            walkA11y(child, depth + 1, screen, out, c)
            child.recycle()
        }
    }

    /** Compose 语义去重，跟 AssistCapture 原来那套一样：同文同位置留一条。 */
    private fun dedup(src: List<AssistCapture.Node>): List<AssistCapture.Node> {
        val kept = ArrayList<AssistCapture.Node>()
        for (n in src) {
            val dup = kept.any { k ->
                k.text == n.text &&
                    kotlin.math.abs(k.rect.centerX() - n.rect.centerX()) < 24 &&
                    kotlin.math.abs(k.rect.centerY() - n.rect.centerY()) < 24
            }
            if (!dup) kept.add(n)
            if (kept.size >= 300) break
        }
        return kept
    }

    // ---------- 环境与探针轮次 ----------

    /**
     * 假设一的证据行：两个 assist 开关、新权限在真机上的实情、
     * canReadScreenContext、上次 show 的 flags。文档查不清的三件事
     * （不带 256 剥多少、权限保护级别、屏幕上下文授权的关系），
     * 这一行加对照轮次比再查一轮文档便宜。
     */
    fun logEnv(ctx: Context, why: String) {
        io.execute {
            val sb = StringBuilder()
            sb.append("sdk=").append(Build.VERSION.SDK_INT)
                .append(" target=").append(ctx.applicationInfo.targetSdkVersion)
                .append(" showFlags=").append(lastShowFlags)
            for (key in listOf("assist_structure_enabled", "assist_screenshot_enabled")) {
                val v = try { Settings.Secure.getInt(ctx.contentResolver, key, -1) }
                    catch (e: Exception) { -2 }
                sb.append(' ').append(key).append('=').append(v)
            }
            val perm = "android.permission.READ_ASSIST_STRUCTURE_SCREEN_CONTENT"
            val info = try { ctx.packageManager.getPermissionInfo(perm, 0) }
                catch (e: Exception) { null }
            sb.append(" 新权限=").append(
                if (info == null) "系统里没有"
                else "保护级别" + (if (Build.VERSION.SDK_INT >= 28) info.protection else @Suppress("DEPRECATION") info.protectionLevel) + "/授予=" +
                    (ctx.checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED))
            sb.append(" canReadScreenContext=").append(canReadScreenContext(ctx))
            val a11y = NailongAccessibilityService.instance
            sb.append(" 无障碍=").append(if (a11y == null) "没连接" else "已连接")
            if (a11y != null) {
                val flags = try { a11y.serviceInfo?.flags ?: -1 } catch (e: Exception) { -1 }
                sb.append("/flags").append(flags)
                    .append("/includeNotImportant=").append(flags and android.accessibilityservice.AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS != 0)
            }
            RunLog.i("控件树", "环境 | 触发=" + why + " " + sb)
        }
    }

    private fun canReadScreenContext(ctx: Context): String {
        // API 37 的接口，编译目标 34 里没有，反射尽力读，读不到就如实说，
        // 不把它写成前置条件
        for (name in listOf("voice_interaction", "voiceinteraction")) {
            try {
                val mgr = ctx.getSystemService(name) ?: continue
                val m = mgr.javaClass.methods.firstOrNull { it.name == "canReadScreenContext" }
                    ?: return "服务在但没这个方法"
                return m.invoke(mgr).toString()
            } catch (e: Exception) { /* 试下一个服务名 */ }
        }
        return "读不到"
    }

    /**
     * 对照探针的一轮。QQ 会话列表、QQ 聊天页、系统设置页各跑三轮：
     * 每轮先在那个页面上长按唤醒一次（assist 回调自己进日志），再跑
     * 这里抓无障碍树，摘要把三份来源的节点数摆在一行里。设置页是
     * 对照组——它要是也空，基本就不是应用自绘的问题。
     * label 只收短标识，防把别的东西写进日志。
     */
    fun probe(ctx: Context, labelRaw: String) {
        val label = labelRaw.filter { it.isLetterOrDigit() || it == '-' || it == '_' }
            .take(24).ifEmpty { "unlabeled" }
        val round = synchronized(this) {
            val n = (probeRounds[label] ?: 0) + 1; probeRounds[label] = n; n
        }
        RunLog.i("控件树", "对照探针开始 | 地点=" + label + " 第" + round + "轮")
        logEnv(ctx, "probe:" + label)
        captureA11y("a11y-probe", "probe:" + label) { tree ->
            val a = lastAssist
            val ageS = if (a != null) (System.currentTimeMillis() - a.at) / 1000 else -1
            RunLog.i("控件树", "对照探针摘要 | 地点=" + label + " 第" + round + "轮" +
                " 无障碍=" + (if (tree == null) "没抓到"
                    else tree.pkg + " visited" + tree.visited + "/文字" + tree.nodes.size) +
                " 最近assist=" + (if (a == null) "还没有（先在这个页面长按唤醒一次）"
                    else a.pkg + " visited" + a.visited + "/文字" + a.nodes.size + "/" + ageS + "秒前") +
                " showFlags=" + lastShowFlags)
        }
    }

    /**
     * 探针的触发口，省得为诊断再做一个界面：
     *   adb shell am broadcast -a com.nailong.shell.TREE_PROBE --es label qq-list
     *   adb shell am broadcast -a com.nailong.shell.SEND_DIAG
     * 广播只能触发计数和标签诊断，屏幕文字、正文都不进日志，探针跑完
     * 这一版可以把接收器整段删掉，交接里标了。
     */
    fun registerProbeReceiver(ctx: Context) {
        if (receiverOn) return
        receiverOn = true
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent?) {
                when (i?.action) {
                    "com.nailong.shell.TREE_PROBE" ->
                        probe(c, i.getStringExtra("label") ?: "unlabeled")
                    "com.nailong.shell.SEND_DIAG" -> SendQueue.runDiag("manual", force = true)
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction("com.nailong.shell.TREE_PROBE")
            addAction("com.nailong.shell.SEND_DIAG")
        }
        try {
            if (Build.VERSION.SDK_INT >= 33)
                ctx.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            else ctx.registerReceiver(receiver, filter)
        } catch (e: Exception) {
            RunLog.w("控件树", "探针广播接收器没注册上 | " + e.javaClass.simpleName)
        }
    }
}
