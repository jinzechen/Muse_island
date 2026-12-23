package com.nailong.shell

import android.app.assist.AssistStructure
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.provider.Settings
import android.util.Log
import android.view.Display

/**
 * 唤醒那一刻的屏幕上下文（2026-12-21 长按页第一段）。
 *
 * 旧版请求了 SHOW_WITH_SCREENSHOT 却没人收截图，控件树只取包名就扔了。
 * 这里把两份系统免费送的数据都留好：截图原图、带绝对坐标的控件文字。
 * 坐标累加扣滚动、Compose 语义去重的思路学 CircleCopy（无许可证，
 * 只学思路、代码自己写）；先查 assist_screenshot_enabled 再等数据、
 * 240ms 看门狗加无障碍兜底，学 Offline Translator 和案例A的诚实状态。
 *
 * 隐私红线：收好不等于带进对话。默认绝不偷带，用户点了「分析当前
 * 窗口」chip 或圈选发送，才把截图和控件文字发给官网（学 Gemini）。
 * 上下文只在内存，下一次唤醒覆盖，不落盘。
 */
/**
 * 字幕只有一个主人（2026-12-21 十四问：同一句话真岛、冻结帧、面板三处同框）。
 *
 * 岛的布局冻结不动，变的只是显示权，所以这里只立一个闸门，岛那边注册实现：
 * - 页面在场（pagePresent）：岛只留常态 150dp 贴挖孔，通话时右侧通话形象
 *   照旧，但不展开字幕、不出任务面板，它这时只是状态标记。
 * - 临时隐身（tempHidden）：选文件、笔圈截图前岛整颗 INVISIBLE。绝不能走
 *   IslandOverlay.hide()，那是拆窗加释放头像的销毁式关闭；要的是显示窗和
 *   触摸窗一起 INVISIBLE，回来原样 VISIBLE。
 * 两个开关都记在闸门自己身上，不靠岛那边记：岛没注册、注册晚了、服务重连，
 * register() 都会把当前状态再推一遍对齐，不会因为时序漏掉一次隐身。
 * 字幕数据还是 FocusNotif 那一份，这里不复制第二份状态。
 */
object IslandGate {
    interface Impl {
        fun onTempHidden(hidden: Boolean, why: String)
        fun onPagePresent(present: Boolean, why: String)
        fun onLockHidden(hidden: Boolean, why: String) {} // s115第三维,默认空实现兼容旧注册方
        /** 岛窗实物：认窗口管理器手里的窗，不认谁记的布尔。 */
        fun islandAttached(): Boolean
        fun windowState(): String
        fun reshow(why: String)
    }

    /** 自检和状态机问岛的唯一口。没注册就是没岛，不装有。 */
    fun islandAttached(): Boolean = try { impl?.islandAttached() == true }
        catch (e: Exception) { false }
    fun windowState(): String = try { impl?.windowState() ?: "岛没注册实现" }
        catch (e: Exception) { "岛窗查询出错" }
    fun reshow(why: String) { try { impl?.reshow(why) } catch (e: Exception) {} }

    @Volatile private var impl: Impl? = null
    @Volatile var tempHidden = false; private set
    @Volatile var pagePresent = false; private set
    @Volatile var lockHidden = false; private set // s115锁屏独立维度,不借tempHidden

    /** 岛现在准不准展开字幕/任务面板。IslandOverlay.update() 每轮读这一句。 */
    val islandMayExpand: Boolean get() = !tempHidden && !pagePresent && !lockHidden

    /** 岛现在实际多高（px）。网页态的上沿贴着它，岛和坞之间整块是网页。 */
    @Volatile var islandHeightPx = 0

    fun register(i: Impl) {
        impl = i
        // 顺序别换：先对齐页面在场，再对齐隐身，隐身永远是最后一句
        try { i.onPagePresent(pagePresent, "岛注册时对齐") } catch (e: Exception) { Log.w("NailongIslandGate", "align page", e) }
        try { i.onTempHidden(tempHidden, "岛注册时对齐") } catch (e: Exception) { Log.w("NailongIslandGate", "align hidden", e) }
        try { i.onLockHidden(lockHidden, "岛注册时对齐") } catch (e: Exception) { Log.w("NailongIslandGate", "align lock", e) }
        Log.i("NailongIslandGate", "registered pagePresent=" + pagePresent + " tempHidden=" + tempHidden)
    }

    fun unregister(i: Impl) { if (impl === i) impl = null }

    fun setTempHidden(hidden: Boolean, why: String) {
        if (tempHidden == hidden) return
        tempHidden = hidden
        val i = impl
        if (i == null) Log.w("NailongIslandGate", "tempHidden=" + hidden + " why=" + why + " 但岛还没注册实现")
        else try { i.onTempHidden(hidden, why) } catch (e: Exception) { Log.w("NailongIslandGate", "tempHidden", e) }
        Log.i("NailongIslandGate", "tempHidden=" + hidden + " why=" + why)
    }

    fun setPagePresent(present: Boolean, why: String) {
        if (pagePresent == present) return
        pagePresent = present
        val i = impl
        if (i == null) Log.w("NailongIslandGate", "pagePresent=" + present + " why=" + why + " 但岛还没注册实现")
        else try { i.onPagePresent(present, why) } catch (e: Exception) { Log.w("NailongIslandGate", "pagePresent", e) }
        Log.i("NailongIslandGate", "pagePresent=" + present + " why=" + why)
    }
    fun setLockHidden(hidden: Boolean, why: String) {
        if (lockHidden == hidden) return
        lockHidden = hidden
        val i = impl
        if (i == null) Log.w("IslandGate", "lockHidden=" + hidden + " why=" + why + " 但岛还没注册实现")
        else try { i.onLockHidden(hidden, why) } catch (e: Exception) { Log.w("IslandGate", "lockHidden", e) }
        Log.i("IslandGate", "lockHidden=" + hidden + " why=" + why)
    }
}

object AssistCapture {
    private const val TAG = "NailongCapture"

    data class Node(val text: String, val rect: Rect, val clickable: Boolean)

    /**
     * 一次捕获，图、控件树、包名、时刻同帧同刻绑死（第 3 段）。
     *
     * 旧的 FreshFrame 只带位图和节点个数，节点本身留在全局槽里，发送时
     * 再回头读——s7 的日志页裁图就这么配上了早先 QQ 的五条文字，代码每
     * 一步都按设计在跑。现在 [nodes] 只可能是跟这张图一起过完
     * [CapturePolicy.judge] 的那棵树：对不上它就是空的，[treeDropped]
     * 写着为什么，发送链想拿旧树凑数都无处下手。全局的 screenshot/nodes
     * 槽只留给唤醒预览和毛玻璃，不许进发送链。
     */
    data class Capture(val bitmap: Bitmap, val nodes: List<Node>, val pkg: String,
                       val at: Long, val round: Int, val treeAt: Long,
                       val treeSource: String, val treeDropped: String,
                       val appPage: AppPage = AppPage.NONE) {   // 捕获时定死,切页标签不变
        /** 给模型看的控件文字。树被丢了就明说丢了，不留一个安静的空缺。 */
        private fun pointInPolygon(x: Float, y: Float,
                                   poly: List<android.graphics.PointF>): Boolean {
            var inside = false; var j = poly.size - 1
            for (i in poly.indices) {
                val xi = poly[i].x; val yi = poly[i].y
                val xj = poly[j].x; val yj = poly[j].y
                if ((yi > y) != (yj > y) &&
                    x < (xj - xi) * (y - yi) / (yj - yi) + xi) inside = !inside
                j = i
            }
            return inside
        }

        fun treeText(onlyIn: Rect? = null, cap: Int = 6000,
                     polygon: List<android.graphics.PointF> = emptyList()): String {
            val sb = StringBuilder()
            sb.append("当前应用：").append(when {
                pkg == "com.nailong.shell" -> "奶龙自己" + when (appPage) {
                    AppPage.HOME -> "的主页"; AppPage.LOG -> "的日志页"
                    AppPage.TALK -> "的通话页"; AppPage.NONE -> "的页面"
                } + "(com.nailong.shell)"
                pkg.isEmpty() -> "没认出来"
                else -> pkg
            })
            if (treeDropped.isNotEmpty()) {
                sb.append("\n这一屏的控件文字我没带：").append(treeDropped)
                    .append("。你只看图说话，别猜图里没写的东西。")
                return sb.toString()
            }
            sb.append("\n屏幕上读到的文字（坐标为像素，左上为原点，跟截图同一刻）：")
            var n = 0
            for (node in nodes) {
                if (onlyIn != null && !Rect.intersects(onlyIn, node.rect)) continue
                // s168严格圈内:节点中心射线法在多边形内才收,圈外角落不带
                if (polygon.size >= 3 && !pointInPolygon(
                        node.rect.exactCenterX(), node.rect.exactCenterY(), polygon)) continue
                val line = "\n[" + node.rect.left + "," + node.rect.top + " " +
                    node.rect.width() + "x" + node.rect.height() + "] " + node.text
                if (sb.length + line.length > cap) { sb.append("\n…（文字太多，后面截断了）"); break }
                sb.append(line); n++
            }
            if (n == 0) sb.append(if (onlyIn != null)
                "\n（圈里没读到控件文字，可能全是图片或自绘界面，你只看图）"
                else "\n（控件树里没读到文字，可能全是图片或自绘界面，你只看图）")
            return sb.toString()
        }
    }

    @Volatile var screenshot: Bitmap? = null
    @Volatile var nodes: List<Node> = emptyList()
    @Volatile var pkg: String = ""
    @Volatile var appLabel: String = ""
    @Volatile var capturedAt = 0L          // 本轮唤醒开始收数据的时刻
    @Volatile var shotAt = 0L              // 截图真正到手的时刻
    @Volatile var shotSource = ""          // system / a11y / none
    @Volatile var treeAt = 0L
    @Volatile var treeSource = "none"   // assist / a11y-preshow / a11y-cache / none（十四问控件树）
    @Volatile var screenshotStripped = false  // 上一轮系统没给截图（Android 17 后台剥夺的信号）
    @Volatile var shotEnabled = true
    @Volatile private var round = 0

    /** 每轮唤醒先查开关再等数据，返回本轮编号给看门狗对账。 */
    fun beginRound(ctx: Context): Int {
        round++
        screenshot = null; nodes = emptyList(); shotAt = 0L; treeAt = 0L
        shotSource = "none"; treeSource = "none"; capturedAt = System.currentTimeMillis()
        TreeDiag.logEnv(ctx, "wake")
        shotEnabled = try {
            Settings.Secure.getInt(ctx.contentResolver, "assist_screenshot_enabled", 1) != 0
        } catch (e: Exception) { true }
        Log.i(TAG, "round=" + round + " assist_screenshot_enabled=" + shotEnabled)
        return round
    }

    fun roundNow(): Int = round

    fun onSystemScreenshot(bmp: Bitmap?) {
        if (bmp == null) {
            Log.w(TAG, "onHandleScreenshot null, watchdog will fall back")
            return
        }
        screenshot = bmp; shotAt = System.currentTimeMillis(); shotSource = "system"
        screenshotStripped = false
        Log.i(TAG, "system screenshot " + bmp.width + "x" + bmp.height +
            " in " + (shotAt - capturedAt) + "ms")
    }

    fun onStructure(ctx: Context, st: AssistStructure?, index: Int = -1,
                    count: Int = -1, focused: Boolean = false) {
        // 十四问集成：本体委托 TreeDiag（后台扫树、自家包名忽略、空不覆盖、
        // 诊断记全）。旧 walk 删了，这里只把结果落进本轮状态
        val myRound = round
        TreeDiag.onStructure(ctx, st, index, count, focused) { tree ->
            if (tree == null || myRound != round) return@onStructure
            if (tree.nodes.isEmpty() && nodes.isNotEmpty()) {
                RunLog.i("控件树", "这轮 assist 是空的, 保留已读到的 " + nodes.size + " 条")
                return@onStructure
            }
            pkg = tree.pkg; appLabel = tree.pkg
            try {
                val ai = ctx.packageManager.getApplicationInfo(pkg, 0)
                appLabel = ctx.packageManager.getApplicationLabel(ai).toString()
            } catch (ignored: Exception) {}
            if (tree.nodes.isNotEmpty()) {
                nodes = tree.nodes; treeSource = "assist"; treeAt = tree.at
            } else {
                val fb = TreeDiag.freshA11y()
                if (fb != null) {
                    nodes = fb.nodes; treeSource = fb.source; treeAt = fb.at
                    RunLog.i("控件树", "assist 空了, 用唤醒前的无障碍快照 | 条数=" +
                        fb.nodes.size + " 来源=" + fb.source)
                } else { nodes = emptyList(); treeSource = "none"; treeAt = tree.at }
            }
            if (pkg.isNotEmpty()) NailongAccessibilityService.curApp = pkg
        }
    }

    /**
     * 无障碍兜底截屏。调用方要先藏起长按页和岛、等合成器把原屏画干净，
     * 再调这里。canTakeScreenshot 已在无障碍配置里声明。
     * 回调在主线程：takeScreenshot 的 executor 以前写的是直接 run()，
     * 成功回调落在系统线程上，调用方还得自己 post 回来，漏一处就是
     * 在错线程碰 View。现在统一在这一层切回主线程。
     */
    fun a11yScreenshot(done: (Boolean) -> Unit) {
        takeShot { bmp, _ ->
            if (bmp != null) {
                screenshot = bmp; shotAt = System.currentTimeMillis(); shotSource = "a11y"
                Log.i(TAG, "a11y screenshot " + bmp.width + "x" + bmp.height +
                    " in " + (shotAt - capturedAt) + "ms")
            }
            done(bmp != null)
        }
    }

    /** errorCode 0=成功，-1=无障碍没连上，其余是系统给的码，原样透出去。 */
    /** 不隐身的真全屏:岛和面板都在图里,就是用户眼睛看到的那张。 */
    fun takeFullShot(done: (Bitmap?) -> Unit) { takeShot { b, _ -> done(b) } }

    /** 带系统码的整屏截图，黑屏像素探针用：code=3 是间隔太短可重试，
     *  其余失败调用方明说没验成，不许装成功。 */
    fun takeFullShotCoded(done: (Bitmap?, Int) -> Unit) { takeShot(done) }

    private fun takeShot(done: (Bitmap?, Int) -> Unit) {
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        val svc = NailongAccessibilityService.instance
        if (svc == null || Build.VERSION.SDK_INT < 30) {
            Log.w(TAG, "a11y screenshot unavailable svc=" + (svc != null) +
                " sdk=" + Build.VERSION.SDK_INT)
            main.post { done(null, -1) }; return
        }
        try {
            svc.takeScreenshot(Display.DEFAULT_DISPLAY,
                { r -> r.run() },
                object : android.accessibilityservice.AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(result: android.accessibilityservice.AccessibilityService.ScreenshotResult) {
                        var soft: Bitmap? = null
                        try {
                            val hw = Bitmap.wrapHardwareBuffer(result.hardwareBuffer, result.colorSpace)
                            soft = hw?.copy(Bitmap.Config.ARGB_8888, false)
                            hw?.recycle()
                        } catch (e: Exception) { Log.w(TAG, "a11y shot convert", e) }
                        try { result.hardwareBuffer.close() } catch (ignored: Exception) {}
                        val b = soft
                        main.post { done(b, if (b != null) 0 else 1) }
                    }
                    override fun onFailure(errorCode: Int) {
                        Log.w(TAG, "a11y screenshot failed code=" + errorCode)
                        main.post { done(null, errorCode) }
                    }
                })
        } catch (e: Exception) { Log.w(TAG, "a11y screenshot", e); main.post { done(null, 1) } }
    }

    /**
     * 隐身之后现截一次完整捕获，圈选和「看当前窗口」共用这一条。
     * 绝不复用唤醒时那张，60 秒放行线删掉了——21 秒、14 秒的旧帧全在
     * 旧放行线以内，那不是失效，是参数就这么定的。
     *
     * 时序是命：先问最上层是哪个应用，再截图，再立刻扫树，最后三者
     * 对账（[CapturePolicy]）。错位类（截图和扫树之间换了应用、树读了
     * 底下那层、树晚到）整套重取一次，还错位就只发图并明说；自家页面
     * 不重取，重取也一样。takeScreenshot 有最小间隔，连点会吃
     * INTERVAL_TIME_SHORT，那不是失败，屏幕这时本来就是干净原屏，
     * 多等 650ms 再截一次用户看不出来。
     *
     * 调用方的合同：自有 UI 已经藏干净，而且等过合成器画完。done(捕获,
     * null) 成功；done(null, 人话原因) 失败。主线程回调。
     */
    fun captureFresh(why: String, done: (Capture?, String?) -> Unit) {
        val t0 = System.currentTimeMillis()
        val myRound = round
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        val own = NailongAccessibilityService.instance?.packageName ?: "com.nailong.shell"
        fun attempt(n: Int, shotTry: Int) {
            val pageAt = Surface.machine.appPage
            TreeDiag.topAppPkg { prePkg ->
                takeShot { bmp, code ->
                    if (bmp == null) {
                        if (code == 3 && shotTry == 1) {
                            RunLog.i("笔圈", "截图间隔太短(code=3)，等650ms在隐身状态下重试")
                            main.postDelayed({ attempt(n, 2) }, 650)
                        } else {
                            val reason = when (code) {
                                -1 -> "无障碍服务没连上，我截不到原屏。你在系统设置里把奶龙无障碍关掉再打开一次。"
                                3 -> "截图点得太密，系统挡了两次。你等一秒再试。"
                                6 -> "这一屏是安全窗口，系统不许截（银行、支付密码页都这样）。"
                                else -> "原屏没截下来（系统码 " + code + "）。我没拿旧画面糊弄你，你再点一次试试。"
                            }
                            RunLog.i("笔圈", "现截失败 why=" + why + " code=" + code)
                            done(null, reason)
                        }
                        return@takeShot
                    }
                    val shotAtMs = System.currentTimeMillis()
                    TreeDiag.captureA11y("a11y-capture", "fresh:" + why, forCapture = true) { tree ->
                        val bounds = Rect(0, 0, bmp.width, bmp.height)
                        val raw = tree?.nodes ?: emptyList()
                        val inBounds = raw.filter { Rect.intersects(it.rect, bounds) }
                        val top = tree?.topPkg ?: ""
                        val verdict = CapturePolicy.judge(prePkg, top, tree?.pkg ?: "", own,
                            shotAtMs, tree?.at ?: 0L, raw.size, inBounds.size,
                            ownPresent = pageAt != AppPage.NONE)
                        if (!verdict.keepTree && verdict.retryable && n == 1) {
                            RunLog.i("笔圈", "图字错位，整套重取一次 | why=" + why + " " +
                                verdict.reason + " 截前=" + prePkg + " 最上层=" + top +
                                " 树=" + (tree?.pkg ?: "无"))
                            main.postDelayed({ attempt(2, 1) }, 250)
                            return@captureA11y
                        }
                        val cap = Capture(bmp,
                            if (verdict.keepTree) inBounds else emptyList(),
                            if (pageAt != AppPage.NONE) own else top.ifEmpty { prePkg },
                            shotAtMs, myRound,
                            tree?.at ?: 0L, tree?.source ?: "none",
                            if (verdict.keepTree) "" else verdict.reason,
                            appPage = pageAt)
                        main.post {
                            // 全局槽只给唤醒预览/毛玻璃，发送链只认 Capture 本体
                            screenshot = bmp; shotAt = shotAtMs; shotSource = "a11y-fresh-" + why
                            RunLog.i("笔圈", "现截成功 why=" + why + " " + bmp.width + "x" + bmp.height +
                                " 第" + n + "套 耗时" + (System.currentTimeMillis() - t0) + "ms" +
                                " 应用=" + cap.pkg.ifEmpty { "无" } + " 截前=" + prePkg.ifEmpty { "无" } +
                                " 控件文字" + cap.nodes.size + "条" +
                                (if (cap.treeDropped.isNotEmpty()) "（树丢了：" + cap.treeDropped + "）"
                                 else "（同帧同刻，树比图晚" + (cap.treeAt - cap.at) + "ms）") +
                                " 轮次" + myRound)
                            done(cap, null)
                        }
                    }
                }
            }
        }
        attempt(1, 1)
    }

    /** 唤醒预览用的控件文字。发送链不许用它——它读的是全局槽，串帧就是这么来的，
     *  发送只认 [Capture.treeText]。 */
    fun treeText(onlyIn: Rect? = null, cap: Int = 6000): String {
        val sb = StringBuilder()
        sb.append("当前应用：").append(appLabel.ifEmpty { pkg.ifEmpty { "未知" } })
        if (pkg.isNotEmpty()) sb.append("（").append(pkg).append("）")
        sb.append("\n屏幕上读到的文字（坐标为像素，左上为原点）：")
        var n = 0
        for (node in nodes) {
            if (onlyIn != null && !Rect.intersects(onlyIn, node.rect)) continue
            val line = "\n[" + node.rect.left + "," + node.rect.top + " " +
                node.rect.width() + "x" + node.rect.height() + "] " + node.text
            if (sb.length + line.length > cap) { sb.append("\n…（文字太多，后面截断了）"); break }
            sb.append(line); n++
        }
        if (n == 0) sb.append("\n（控件树里没读到文字，可能全是图片或自绘界面）")
        return sb.toString()
    }

    fun describe(): String =
        "shot=" + shotSource + (if (shotAt > 0) "/" + (shotAt - capturedAt) + "ms" else "") +
            " nodes=" + nodes.size + " treeSrc=" + treeSource + " pkg=" + pkg
}
