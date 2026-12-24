package com.nailong.shell

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * 送达队列（2026-12-21 十四问，见 长按页/送达与日志/4-工程实施报告 第二三四段）。
 *
 * 之前发送是一锤子买卖：先清空输入框、先画气泡，注入死在 no-composer
 * 就全丢了，「截图我没丢」是句空话，因为截图只活在内存里。这个队列把
 * 顺序倒过来，几条规矩写死在代码里，不靠调用点自觉：
 *
 *  - **进了队列才算数。** 文字和截图先落到私有目录，气泡从队列渲染，
 *    输入框等入队成功才清。进程死了、手机重启了，条目和图片都还在。
 *  - **送达只认回执。** 每条带一行看得见的尾巴「（长按页 13:32:07 · s12）」，
 *    官网对话里出现带这条尾巴的新消息 id 才翻「已送达」（认领在 SendJs）。
 *    点了发送钮、框空了，都只是旁证。哈希只进日志当旁证，长文渲染后
 *    对不齐，拿它当判据只会误判。
 *  - **未知是一档正式状态。** 点过发送、回执没来，就是「没确认到，可能
 *    已经发了」，绝不自动重发。点发送之前页面侧同步调 [bridgeJournal]
 *    把基线和点击时刻落盘，桥不回 ok 不许点，所以重启后也分得清
 *    「点过没确认」和「压根没点」。重发未知条目之前必须先对账。
 *  - **一条坏截图憋不死后面所有话。** 自己卡住的条目（图附不上、字
 *    塞不进）攒够三次转「卡住」，用户能跳过；未知的条目不挡路，
 *    后面的照常按顺序发。
 *
 * 通话态没输入框的顺序按 no-composer 定案：先通话界面自己的聊天入口，
 * 再页面自己的粘贴监听（每轮通话只试一次，没反应就作废），排队等
 * composer 是兜底而且一直在。第二个同会话页面这版没进包——通话时
 * CPU 已经 118%，两个页面会不会互踢也没验过，交接里写明了门槛。
 * 让用户亲手发只留作网页降级，不算修复，所以队列的默认出口永远是
 * 我们自己发出去。
 *
 * 日志只记标签、长度、带盐哈希、数字和枚举，正文永不入日志。
 * 队列的形状参考 matrix-rust-sdk（Apache-2.0，思路参考、代码自己写），
 * 尝试次数和错误时间的记法参考 thunderbird-android（Apache-2.0）。
 */
object SendQueue {

    enum class State { QUEUED, SENDING, DELIVERED, UNKNOWN, STUCK }
    enum class Source { TYPED, ANALYZE, CROP, EXTRACT, FILE }

    /** 图的确认是单独一段：文字到了不等于图到了，气泡要能分开说。 */
    enum class ImgState { NONE, WAITING, CONFIRMED, MISSING }

    /**
     * 气泡要的全部东西，一个对象驱动全部显示（布局块只管画）。
     * [human] 是这条现在该说的人话，状态和原因已经拼好了，界面别再
     * 自己发明文案——日志里的人话和气泡上的人话对不上，本身就是 bug。
     */
    data class Bubble(
        val id: String,
        val source: Source,
        val display: String,          // 气泡正文：打字是原话，分析/提取是短标题
        val state: State,
        val reason: String,           // 机器原因码，日志和调试用
        val human: String,            // 状态行人话，没送达绝不说成已发送
        val createdAt: Long,
        val shotAt: Long,             // 截图时刻，0=没图
        val imageFile: File?,         // 落盘的截图，缩略图直接读它
        val imgState: ImgState,
        val attempts: Int,
        val canRetry: Boolean,        // 未知/卡住：重发（未知的重发会先对账）
        val canSkip: Boolean,         // 只有卡住的能跳过
        val canDelete: Boolean,
        val canClearAttachment: Boolean = false,  // 输入区附件堵着：一键清理出口
        val videoFile: File? = null,   // s168视频卡:落盘视频本体,点卡播放
        val durationMs: Long = 0L,
        val attachBytes: Long = 0L,
        val isVideo: Boolean = false,
        val attachMime: String = "",
        val origName: String = ""
    )

    /** 页面此刻的实情，WebCapsule 提供。队列不直接碰 WebView。 */
    data class Page(val hasWeb: Boolean, val health: String,
                    val inCall: Boolean, val dialing: Boolean)

    interface Transport {
        fun pageState(): Page
        /** 在官网页面里跑一段 JS，回调给解码后的字符串（跑不了给 null）。 */
        fun eval(js: String, cb: (String?) -> Unit)
        /**
         * 屏外页面自己短暂唤醒（第 3 段）。探针实测 hidden 时官网不渲染，
         * 「只有我打开网页它才会发」不能再让用户当开关。实现方把窗留在
         * 屏外只点亮 View，处理完 [pageWorkDone] 退回去；不重载、不断通话。
         * cb 给一行证据（visibilityState 前后、消息条数）。
         */
        fun wakePage(why: String, cb: (String) -> Unit) { cb("no-wake") }
        fun pageWorkDone(why: String) {}
    }

    // 60 秒放行线删了（第 3 段）：看当前窗口必须现截，没有「够新鲜的旧图」
    private const val ACK_TEXT_MS = 10_000L
    private const val ACK_IMG_MS = 30_000L
    private const val INJECT_TIMEOUT_MS = 25_000L
    private const val MAX_FAILURES = 3
    private const val KEEP_DELIVERED = 50

    private class Entry(
        val id: String,
        var source: Source,
        var display: String,
        var wire: String,             // 真发进官网的全文，尾巴已经在里面
        var imageName: String,
        var createdAt: Long,
        var shotAt: Long,
        var state: State = State.QUEUED,
        var reason: String = "",
        var lastInCall: Boolean = false,
        var attempts: Int = 0,        // 自己卡住的次数，排队等条件不算
        var lastError: String = "",
        var lastErrorAt: Long = 0L,
        var clickedAt: Long = 0L,     // journal 落盘的时刻，0=没点过发送
        var baseline: JSONArray = JSONArray(),
        var ackMsgHash: String = "",
        var deliveredAt: Long = 0L,
        var imgState: ImgState = ImgState.NONE,
        var skipped: Boolean = false,
        var notBefore: Long = 0L,     // 入口点过没出来这类情况的冷却，只在内存
        var waitHits: Int = 0,        // 等条件撞墙的次数，满了让出队头
        // 附件 journal（塞进页面之前落盘）：唯一名字/字节数/哈希/MIME，
        // 输入区躺着残留时靠它认领。blobs 是预览出现时页面回报的
        var attachName: String = "",
        var attachMime: String = "",
        var attachBytes: Long = 0L,
        var attachHash: String = "",
        var attachBlobs: JSONArray = JSONArray(),
        var origName: String = "",
        var thumbName: String = "",    // s168视频海报缩略图
        var durationMs: Long = 0L
    )

    private val lock = Any()
    private val entries = ArrayList<Entry>()
    private var seq = 0
    private var dir: File? = null
    private var salt = ""
    @Volatile private var transport: Transport? = null
    @Volatile private var appCtx: Context? = null
    private var inFlight: String? = null       // 正在注入或等回执的那条，一次只有一条
    private var inFlightClicked = false
    private var pasteTriedThisCall = false
    private var pasteTriesThisCall = 0
    private val waitSince = HashMap<String, Long>()
    private var pasteTriedAt = 0L
    private val diagAt = HashMap<String, Long>()
    private val attachJournal = ArrayList<JSONObject>()  // 含已送达/已删的，残留多半是它们的
    private var probeInFlight = false
    private var probeSince = 0L
    @Volatile private var lastDeliveredId = ""

    @Volatile private var suppressChooserUntil = 0L

    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor { r ->
        Thread(r, "nailong-sendqueue").apply { isDaemon = true }
    }

    /** 队列一变就在主线程回调全量气泡，布局块整表重画就行，别自己维护增量。 */
    @Volatile var listener: ((List<Bubble>) -> Unit)? = null

    // ---------- 生命周期 ----------

    fun init(ctx: Context) {
        appCtx = ctx.applicationContext
        synchronized(lock) {
            if (dir != null) return
            val d = File(ctx.applicationContext.filesDir, "sendqueue")
            d.mkdirs()
            dir = d
            val saltFile = File(d, "salt")
            salt = try {
                if (saltFile.exists()) saltFile.readText().trim()
                else {
                    // 带本机随机盐，短句子的哈希才不能被字典反查
                    val b = ByteArray(16); java.security.SecureRandom().nextBytes(b)
                    val s = b.joinToString("") { "%02x".format(it) }
                    saltFile.writeText(s); s
                }
            } catch (e: Exception) { "nosalt" }
            load()
            var unknowns = 0; var requeued = 0
            for (e in entries) {
                if (e.state == State.SENDING) {
                    // 进程死在发送半路：点过的只能对账，没点过的回队列。
                    // journal 就是为这一刻写的。
                    if (e.clickedAt > 0) { e.state = State.UNKNOWN; e.reason = "process-died-after-click"; unknowns++ }
                    else { e.state = State.QUEUED; e.reason = ""; requeued++ }
                }
            }
            if (entries.isNotEmpty()) {
                RunLog.i("送达", "队列恢复了，" + entries.size + " 条 | " + describeLocked() +
                    " 死在半路转未知=" + unknowns + " 回队列=" + requeued)
                persistLocked()
            }
        }
        notifyChanged()
    }

    fun attach(t: Transport) {
        transport = t
        kick("attach")
    }

    /** 页面（重新）能用了：待确认表重新注入，未知的顺手对一遍账。 */
    fun onPageReady(why: String) {
        reinstallPending(why)
        val unknowns = synchronized(lock) {
            entries.filter { it.state == State.UNKNOWN }.map { it.id }
        }
        // 对账不用等用户点：页面回来先自己查，查到了气泡直接翻已送达
        unknowns.forEachIndexed { i, id ->
            main.postDelayed({ reconcile(id) { } }, 600L + i * 400L)
        }
        reviveStuckWaits("page-ready:" + why) // s277页面回来,等待卡住的自动续发
        kick("page-ready:" + why)
    }

    /**
     * 长按唤醒的队列冲刷（第 6 问）。s20/s21 堵了三分钟、他亲手点开
     * 网页才冲出去，就是因为没人负责这一步：页面点亮、判活之后当场
     * 清冷却（条件变了，旧冷却没道理继续罚）、未知条目先对账、查不到
     * 回队列自动补发。字和截图一条不丢，也不等用户点。
     */
    fun flushOnWake(why: String) {
        val unknowns = synchronized(lock) {
            var cleared = 0
            for (e in entries) if (e.state == State.QUEUED && e.notBefore > 0) {
                e.notBefore = 0; e.waitHits = 0; cleared++
            }
            if (cleared > 0) persistLocked()
            RunLog.i("送达", "唤醒冲刷队列(" + why + ") | " + describeLocked() +
                " 清了冷却=" + cleared)
            entries.filter { it.state == State.UNKNOWN }.map { it.id }
        }
        reinstallPending("唤醒冲刷")
        unknowns.forEachIndexed { i, id ->
            main.postDelayed({
                reconcile(id) { found ->
                    if (!found) {
                        synchronized(lock) {
                            entries.firstOrNull { it.id == id && it.state == State.UNKNOWN }?.let {
                                it.state = State.QUEUED; it.reason = ""; it.clickedAt = 0
                                it.baseline = JSONArray(); it.notBefore = 0; persistLocked()
                            }
                        }
                        RunLog.i("送达", "未知条目对账没查到,自动回队列补发,不等你点 | act=" + id)
                        notifyChanged(); kick("wake-resend")
                    }
                }
            }, 400L + i * 400L)
        }
        kick("wake-flush")
    }

    fun onCallTransition(inCall: Boolean) {
        pasteTriedThisCall = false; pasteTriesThisCall = 0
        RunLog.i("送达", (if (inCall) "通话开始" else "通话结束") +
            "，跑一次诊断探针并看看队列 | " + describe())
        // 定案要的两个探针点：接通后一份、挂断后一份，composer 真身
        // 和通话层按钮表就靠这两份原文。延迟一点等布局稳住。
        main.postDelayed({ runDiag(if (inCall) "in-call" else "after-call") }, 1200)
        // s277通话已结束文字态发送直达:假通话期等没输入框卡住的条目
        // (从没点过发送)自动回队列,不等用户点重发;点过的UNKNOWN不碰
        if (!inCall) reviveStuckWaits("after-call")
        kick(if (inCall) "in-call" else "after-call")
    }

    fun describe(): String = synchronized(lock) { describeLocked() }

    private fun describeLocked(): String {
        val c = State.values().associateWith { s -> entries.count { it.state == s } }
        return "队列 排队=" + c[State.QUEUED] + " 发送中=" + c[State.SENDING] +
            " 未知=" + c[State.UNKNOWN] + " 卡住=" + c[State.STUCK] +
            " 已送达=" + c[State.DELIVERED]
    }

    // ---------- 三条链的入口 ----------

    /**
     * 打字。入队成功（落盘了）才回调，调用方这时候才能清输入框。
     * 回调在主线程，null 就是落盘失败，原文必须留在框里。
     */
    fun enqueueTyped(text: String, cb: (Bubble?) -> Unit) {
        val t = text.trim()
        if (t.isEmpty()) { cb(null); return }
        io.execute {
            val b = synchronized(lock) {
                val e = newEntry(Source.TYPED, t, t, "", 0L)
                if (e == null) null else {
                    RunLog.i("送达", "你打的话进队列了 | act=" + e.id + " len=" + t.length +
                        " hash=" + salted(t))
                    bubbleLocked(e)
                }
            }
            main.post { cb(b) }
            notifyChanged(); kick("enqueue-typed")
        }
    }

    /**
     * 分析当前窗口（圈选同一条链，crop 不为空就是圈选）。
     * 截图缩放、JPEG 编码、落盘全在后台线程，主线程只等回调画气泡。
     * [treeText] 是点击那一刻的控件文字快照，调用方当场取好再传进来，
     * 别等编码完了再读，那时候树可能已经换了一轮。
     * 截图时间写进尾巴和正文：排队几分钟后才发的图，本来就该说清
     * 它是几点的画面，不然奶龙会当成现在的屏幕。
     */
    fun enqueueAnalysis(bitmap: Bitmap?, crop: Rect?, shotAt: Long,
                        treeText: String, treeNodes: Int, png: Boolean = false,
                        cb: (Bubble?) -> Unit) {
        val clickedAt = System.currentTimeMillis()
        io.execute {
            val jpeg = if (bitmap != null) try { jpegOf(bitmap, crop, png) }
                catch (e: Exception) { null } else null
            val what = if (crop != null) "我圈出来的这一块" else "我现在这个窗口"
            val ageS = if (shotAt > 0) (clickedAt - shotAt) / 1000 else -1
            val sb = StringBuilder()
            sb.append("奶龙，看看").append(what)
                .append("，说说这是什么、有什么值得注意的，我接下来能怎么操作。")
            if (jpeg != null && shotAt > 0) {
                sb.append("\n截图时间 ").append(clock(shotAt))
                if (ageS > 30) sb.append("（这是 ").append(ageS)
                    .append(" 秒前的画面，不一定是现在的屏幕，你回的时候提一句）")
                sb.append("。")
            }
            if (jpeg == null) sb.append("\n这次没拿到截图，只有下面读到的文字。")
            sb.append("\n\n").append(treeText)
            val b = synchronized(lock) {
                val e = newEntry(if (crop != null) Source.CROP else Source.ANALYZE,
                    "分析" + what, sb.toString(), "", if (jpeg != null) shotAt else 0L)
                if (e == null) null else {
                    if (jpeg != null) {
                        val name = "img-" + e.id + if (png) ".png" else ".jpg"
                        val ok = try {
                            FileOutputStream(File(dir, name)).use { it.write(jpeg); it.fd.sync() }
                            true
                        } catch (ex: Exception) { false }
                        if (ok) {
                            e.imageName = name; e.imgState = ImgState.WAITING
                            e.origName = if (crop != null) (if (png) "crop.png" else "crop.jpg") else "window.jpg"
                            e.attachName = FilePolicy.wireName(e.id, e.origName)
                            e.attachMime = if (png) "image/png" else "image/jpeg"; e.attachBytes = jpeg.size.toLong()
                            e.attachHash = sha256(jpeg)
                            persistLocked()
                        }
                        else RunLog.w("分析", "截图落盘失败，这条只能带文字 | act=" + e.id)
                    }
                    RunLog.i("分析", "分析请求进队列了，截图" +
                        (if (e.imageName.isNotEmpty()) "已经落盘" else "没有") +
                        " | act=" + e.id + " crop=" + (crop != null) +
                        " imgBytes=" + (jpeg?.size ?: 0) + " 截图年龄=" + ageS + "s" +
                        " 控件文字=" + treeNodes + " len=" + e.wire.length)
                    bubbleLocked(e)
                }
            }
            main.post { cb(b) }
            notifyChanged(); kick("enqueue-analyze")
        }
    }

    /**
     * 提取窗口文字的发送口。以前 extractText() 从头到尾只有两句本地
     * 显示，这个会话按设计就收不到；现在「看看读到的文字」先本地给
     * 用户核对，点「发给奶龙」走这里，跟打字同一条带回执的链。
     */
    fun enqueueExtract(treeText: String, nodeCount: Int, cb: (Bubble?) -> Unit) {
        io.execute {
            val wire = "奶龙，这是我当前窗口里读到的文字（" + nodeCount +
                " 条，坐标为像素）。你看看这是什么界面、有什么值得注意的。\n\n" + treeText
            val b = synchronized(lock) {
                val e = newEntry(Source.EXTRACT, "我当前窗口读到的文字（" + nodeCount + " 条）",
                    wire, "", 0L)
                if (e == null) null else {
                    RunLog.i("分析", "提取的文字进队列了，这次是真发 | act=" + e.id +
                        " 节点=" + nodeCount + " len=" + wire.length)
                    bubbleLocked(e)
                }
            }
            main.post { cb(b) }
            notifyChanged(); kick("enqueue-extract")
        }
    }


    /**
     * 加号选的文件（第 3 段）。只拷用户亲手选中的这一个 Uri，不扫文件夹；
     * 超限和类型不对当场回人话，不进队列装样子。同步做完，调用方放后台
     * 线程——Uri 的授权挂在选择器那次回路上，拷完再撤任务最稳。
     * 返回 null = 进队列了，不然是说给用户听的那句话。
     */
    fun enqueuePickedFile(ctx: Context, uri: android.net.Uri): String? {
        val cr = ctx.contentResolver
        var name = "file"; var bytes = -1L
        try {
            cr.query(uri, null, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val ni = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                    val si = c.getColumnIndex(android.provider.OpenableColumns.SIZE)
                    if (ni >= 0) c.getString(ni)?.let { name = it }
                    if (si >= 0 && !c.isNull(si)) bytes = c.getLong(si)
                }
            }
        } catch (e: Exception) { /* 名字拿不到就用 file，大小读的时候再量 */ }
        val mime = (cr.getType(uri) ?: "").lowercase()
        if (bytes > 0) FilePolicy.rejectReason(name, mime, bytes)?.let {
            RunLog.i("上传", "选的文件没放行 | 类型=" + mime + " 字节=" + bytes)
            return it
        }
        val raw = try {
            cr.openInputStream(uri)?.use { it.readBytes() }
        } catch (e: Exception) { null } ?: return "「$name」我读不出来（可能被移走了），没发。"
        FilePolicy.rejectReason(name, mime, raw.size.toLong())?.let { return it }
        var data = raw; var outMime = mime; var outName = name; var note = ""
        if (raw.size > FilePolicy.MAX_BYTES && FilePolicy.isImage(mime)) {
            // v41:只有大图压 JPEG。视频/音频/文档在各自上限内直通
            // (视频 24MB,FilePolicy 已放行)——旧版视频>8MB误入图片
            // 解码,必然失败报「太大又压不动」(s48 真机实锤)
            val bmp = try {
                val o = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                android.graphics.BitmapFactory.decodeByteArray(raw, 0, raw.size, o)
                var sample = 1
                while (o.outWidth / sample > 1600 || o.outHeight / sample > 1600) sample *= 2
                android.graphics.BitmapFactory.decodeByteArray(raw, 0, raw.size,
                    android.graphics.BitmapFactory.Options().apply { inSampleSize = sample })
            } catch (e: Exception) { null } ?: return "「$name」太大又压不动，我没发。"
            val out = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.JPEG, 82, out)
            data = out.toByteArray(); outMime = "image/jpeg"
            outName = name.substringBeforeLast('.', name) + ".jpg"
            note = "原图 " + FilePolicy.humanBytes(raw.size.toLong()) +
                " 太大，我压成了 " + FilePolicy.humanBytes(data.size.toLong()) + " 的 JPEG。"
            if (data.size > FilePolicy.MAX_BYTES) return "「$name」压完还是太大，我没发。"
        }
        val wire = "奶龙，我亲手选了一个文件给你：「" + name + "」（" +
            FilePolicy.humanBytes(data.size.toLong()) + "，" + outMime + "）。" +
            (if (note.isNotEmpty()) note else "") + "你看看它是什么、有什么值得注意的。"
        // v32去重:同一文件已在队列/发送中就不再进第二条(20:16 s36/s37
        // 同图两条交替重试、气泡跳,修好还会发两遍)
        val dataHash = sha256(data)
        synchronized(lock) {
            val dup = entries.firstOrNull {
                it.attachHash == dataHash && dataHash.isNotEmpty() &&
                    (it.state == State.QUEUED || it.state == State.SENDING)
            }
            if (dup != null) {
                RunLog.i("上传", "同一文件已在队列,不重复进队 | act=" + dup.id)
                return "这个文件已经在发送队列里了，我没重复发。"
            }
        }
        val b = synchronized(lock) {
            val e = newEntry(Source.FILE, "文件「" + name + "」· " +
                FilePolicy.humanBytes(data.size.toLong()), wire, "", 0L)
            if (e == null) null else {
                val local = "file-" + e.id + ".bin"
                val ok = try {
                    FileOutputStream(File(dir, local)).use { it.write(data); it.fd.sync() }; true
                } catch (ex: Exception) { false }
                if (!ok) { entries.remove(e); persistLocked(); null } else {
                    e.imageName = local; e.origName = outName
                    e.attachName = FilePolicy.wireName(e.id, outName)
                    e.attachMime = outMime; e.attachBytes = data.size.toLong()
                    e.attachHash = sha256(data)
                    e.imgState = ImgState.WAITING
                    persistLocked()
                    RunLog.i("上传", "你选的文件进队列了，后台经已登录页面发，不进网页不断通话 | act=" +
                        e.id + " 类型=" + outMime + " 字节=" + data.size +
                        " 唯一名字=" + e.attachName + " 哈希=" + e.attachHash.take(12))
                    bubbleLocked(e)
                }
            }
        }
        if (b == null) return "「$name」没存上盘，没发出去。你再选一次试试。"
        if (FilePolicy.isVideo(outMime)) makeVideoThumb(b.id)
        notifyChanged(); kick("enqueue-file")
        return if (note.isNotEmpty()) note + "已经进发送队列了。" else null
    }

    /** s168视频海报:官方MediaMetadataRetriever抽1秒帧+时长,落盘给对话框视频卡。 */
    private fun makeVideoThumb(id: String) {
        try {
            val src = synchronized(lock) {
                entries.firstOrNull { it.id == id }?.let { File(dir, it.imageName) }
            } ?: return
            val mmr = android.media.MediaMetadataRetriever()
            mmr.setDataSource(src.absolutePath)
            val dur = mmr.extractMetadata(
                android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            val frame = mmr.getFrameAtTime(1_000_000,
                android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: mmr.getFrameAtTime(0, android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            mmr.release()
            var thumb = ""
            if (frame != null) {
                val scale = minOf(1f, 720f / maxOf(frame.width, 1))
                val small = if (scale < 1f) Bitmap.createScaledBitmap(frame,
                    (frame.width * scale).toInt().coerceAtLeast(1),
                    (frame.height * scale).toInt().coerceAtLeast(1), true) else frame
                thumb = "thumb-$id.jpg"
                FileOutputStream(File(dir, thumb)).use {
                    small.compress(Bitmap.CompressFormat.JPEG, 82, it); it.fd.sync()
                }
            }
            synchronized(lock) {
                entries.firstOrNull { it.id == id }?.let {
                    it.thumbName = thumb; it.durationMs = dur; persistLocked()
                }
            }
            RunLog.i("上传", "视频海报卡做好了 | act=" + id + " 时长ms=" + dur +
                " 海报=" + thumb.isNotEmpty())
        } catch (e: Exception) {
            RunLog.w("上传", "视频海报抽帧失败,卡片占位显示 | act=" + id + " " +
                e.javaClass.simpleName)
        }
    }

    private fun sha256(data: ByteArray): String = try {
        MessageDigest.getInstance("SHA-256").digest(data)
            .joinToString("") { "%02x".format(it) }
    } catch (e: Exception) { "" }

    // ---------- 用户对条目的操作 ----------

    /** s277等待型卡住自动复活:reason=wait-timeout:* 且 clickedAt=0
     *  (从没点过发送,重发零重复风险)的STUCK回QUEUED并清冷却;
     *  QUEUED的旧冷却一并清(条件已变)。点过的条目绝不自动重发。 */
    fun reviveStuckWaits(why: String) {
        var n = 0
        synchronized(lock) {
            for (e in entries) {
                if (e.state == State.STUCK && e.clickedAt == 0L &&
                    e.reason.startsWith("wait-timeout:")) {
                    e.state = State.QUEUED; e.reason = ""; e.attempts = 0
                    e.skipped = false; e.notBefore = 0; e.waitHits = 0
                    waitSince.remove(e.id); n++
                } else if (e.state == State.QUEUED && e.notBefore > 0) {
                    e.notBefore = 0
                }
            }
            if (n > 0) persistLocked()
        }
        if (n > 0) {
            RunLog.i("送达", "等待卡住的" + n + "条自动回队列续发（" + why + "）")
            notifyChanged(); kick("revive:" + why)
        }
    }

    /**
     * 重发。未知条目先对账：对话里已经有这条尾巴就翻已送达、绝不发
     * 第二遍；确认没有才回队列。回调给一句人话，界面照着显示。
     */
    fun retry(id: String, cb: (String) -> Unit) {
        val state = synchronized(lock) { entries.firstOrNull { it.id == id }?.state }
        when (state) {
            State.UNKNOWN -> reconcile(id) { found ->
                if (found) main.post { cb("对过账了，这条其实已经在对话里，我没重发。") }
                else {
                    synchronized(lock) {
                        entries.firstOrNull { it.id == id }?.let {
                            it.state = State.QUEUED; it.reason = ""; it.clickedAt = 0
                            it.baseline = JSONArray(); it.notBefore = 0
                            waitSince.remove(id); persistLocked()
                        }
                    }
                    RunLog.i("送达", "未知条目对账没查到，你点了重发，回队列 | act=" + id)
                    notifyChanged(); kick("retry-unknown")
                    main.post { cb("对话里没查到这条，我重新排队发。") }
                }
            }
            State.STUCK -> {
                synchronized(lock) {
                    entries.firstOrNull { it.id == id }?.let {
                        it.state = State.QUEUED; it.attempts = 0; it.reason = ""
                        it.skipped = false; it.notBefore = 0
                        waitSince.remove(id); persistLocked()
                    }
                }
                RunLog.i("送达", "卡住的条目你点了重发 | act=" + id)
                notifyChanged(); kick("retry-stuck")
                main.post { cb("好，我再试这条。") }
            }
            else -> main.post { cb("这条现在不用重发。") }
        }
    }

    /** 跳过卡住的条目：它还留着能重发或删，只是不再挡后面的话。 */
    fun skip(id: String) {
        synchronized(lock) {
            entries.firstOrNull { it.id == id }?.let { it.skipped = true; persistLocked() }
        }
        RunLog.i("送达", "你跳过了卡住的那条，后面的接着发 | act=" + id)
        notifyChanged(); kick("skip")
    }

    fun delete(id: String) {
        synchronized(lock) {
            val e = entries.firstOrNull { it.id == id } ?: return
            if (e.imageName.isNotEmpty()) try { File(dir, e.imageName).delete() } catch (x: Exception) {}
            entries.remove(e); waitSince.remove(id)
            if (inFlight == id) { inFlight = null; inFlightClicked = false }
            persistLocked()
        }
        RunLog.i("送达", "你删了一条队列里的消息 | act=" + id)
        notifyChanged(); kick("delete")
    }

    /** 「打开网页自己发」降级口要的全文。默认出口还是我们发，这只是备选。 */
    fun wireText(id: String): String =
        synchronized(lock) { entries.firstOrNull { it.id == id }?.wire ?: "" }

    // ---------- 引擎 ----------

    /**
     * 队列的脉搏。现有轮询每轮调一次就行，队列空了或有条目在飞时
     * 第一行就返回，不新开定时器、不添 CPU。
     */
    fun hasPendingWork(): Boolean = synchronized(lock) {
        entries.any { it.state == State.QUEUED || it.state == State.SENDING || it.state == State.UNKNOWN } }

    /** s114重载逃生:队列有活默认挡重载,但页面判死(发不出,条目保留、
     *  未知重载后先对账)或UNKNOWN超龄60秒且没有正在注入的条目时放行,
     *  不被队列永久挡死。正在注入(SENDING)且页面没判死时不掐。 */
    fun pendingBlocksReload(pageDead: Boolean): Boolean = synchronized(lock) {
        val pend = entries.filter {
            it.state == State.QUEUED || it.state == State.SENDING || it.state == State.UNKNOWN }
        if (pend.isEmpty() || pageDead) return@synchronized false
        // s277从没点过发送的条目不挡重载:假通话页没输入框、队列等框、
        // 重载被队列挡=互堵卡死。条目已落盘,重载后对账续发零重复
        if (pend.all { it.clickedAt == 0L }) return@synchronized false
        val now = System.currentTimeMillis()
        val oldestUnknown = pend.filter { it.state == State.UNKNOWN }
            .minOfOrNull { if (it.clickedAt > 0) it.clickedAt else it.createdAt }
        val unknownAged = oldestUnknown != null && now - oldestUnknown > 60_000L
        !(unknownAged && pend.none { it.state == State.SENDING })
    }
    fun kick(why: String) {
        val t = transport ?: return
        val now = System.currentTimeMillis()
        val head = synchronized(lock) {
            if (inFlight != null) return
            if (probeInFlight) {
                // 唤醒最多等 2 秒级、探针坏情况也是 2 秒级（探针量到的：
                // 轮询往返中位 689ms、坏的到 2 秒）。5 秒还没回来就释放，
                // 别让一次没回调把整个队列钉死
                if (now - probeSince < 5_000) return
                RunLog.w("送达", "发送探针 5 秒没回话，我释放占位继续")
                probeInFlight = false
            }
            // 冷却中的跳过、撞墙满两次的让位、卡住的不挡路（QueuePolicy）。
            // 旧写法队头等条件时整队空等，s4 就是这么陪 s3 等了五分钟
            val id = QueuePolicy.pick(entries.map {
                QueuePolicy.Item(it.id, it.state.name, it.notBefore, it.waitHits) }, now)
                ?: return
            entries.firstOrNull { it.id == id } ?: return
        }
        // v50 锁屏闸：锁着不发队列（通话中锁屏也不新发），解锁 USER_PRESENT 踢回来
        appCtx?.let { if (LockGate.isLocked(it)) { setWait(head.id, "locked", false, log = true); return } }
        val page = t.pageState()
        val gate = when {
            !page.hasWeb -> "no-webview"
            // s114/s116拨号/loading不挡:租约露出探针优先,composer在就发
            page.health == "error-page" || page.health == "render-gone" ||
                page.health.startsWith("http") || page.health.startsWith("net") ->
                "page-" + page.health
            else -> ""
        }
        if (gate.isNotEmpty()) { setWait(head.id, gate, page.inCall, log = false); return }
        synchronized(lock) { probeInFlight = true; probeSince = now }
        // 屏外先唤醒再探针：hidden 时官网自己不渲染（探针 12/12 实测），
        // 拿 hidden 的 DOM 判「没输入框」是冤枉它。唤醒只点亮屏外的窗，
        // 不重载、不断通话，处理完退回去
        t.wakePage("send:" + head.id) { wake ->
            if (wake.isNotEmpty()) RunLog.i("送达", "页面唤醒 | act=" + head.id + " " + wake)
            if (wake.startsWith("send-not-ready")) {
                synchronized(lock) { probeInFlight = false }
                recordWait(head.id, "send-not-ready", page.inCall, 2_500); return@wakePage
            }
            t.eval(SendJs.PROBE_JS) { v ->
                synchronized(lock) { probeInFlight = false }
                val o = try { JSONObject(v ?: "{}") } catch (e: Exception) { JSONObject() }
                if (o.has("err")) {
                    recordWait(head.id, "probe-err", page.inCall, 2_500); return@eval
                }
                val composer = o.optBoolean("composer")
                val entry = o.optString("entry")
                val inCall = o.optBoolean("inCall", page.inCall)
                val pasteAllowed = if (inCall)
                    pasteTriesThisCall < 3 && System.currentTimeMillis() - pasteTriedAt > 10_000
                    else System.currentTimeMillis() - pasteTriedAt > 30_000
                if (!composer && entry.isEmpty() && !pasteAllowed) {
                    recordWait(head.id, "no-composer", inCall, 2_500)
                    runDiag(if (inCall) "no-composer-in-call" else "no-composer")
                    return@eval
                }
                if (!composer && o.optBoolean("entryDisabled")) {
                    recordWait(head.id, "chat-entry-disabled", inCall, 2_500); return@eval
                }
                startAttempt(head.id, inCall,
                    tryPaste = !composer && entry.isEmpty() && pasteAllowed,
                    probe = o, why = why)
            }
        }
    }

    /** s114 wait预算收口:所有wait/gate路径共用。草稿/附件/锁屏豁免
     *  (且不累计豁免期);其余等满预算转STUCK明说,不无限排队。调用方持lock。 */
    private fun applyWaitBudgetLocked(e: Entry, reason: String): Boolean {
        if (reason in setOf("composer-has-draft", "composer-has-attachment",
                "own-attachment-stuck", "locked")) { waitSince.remove(e.id); return false }
        val since = waitSince.getOrPut(e.id) { System.currentTimeMillis() }
        val budget = if (reason in setOf("dialing", "no-composer",
                "chat-entry-disabled", "chat-entry-no-composer")) 15_000L else 30_000L
        if (System.currentTimeMillis() - since <= budget) return false
        e.state = State.STUCK; e.reason = "wait-timeout:" + reason; waitSince.remove(e.id)
        RunLog.w("送达", "等满预算转卡住明说 | act=" + e.id + " " + e.reason)
        return true
    }

    /** 等条件撞一次墙：记次数、给冷却、立刻看看后面有没有能先走的。 */
    private fun recordWait(id: String, reason: String, inCall: Boolean, cooldownMs: Long) {
        synchronized(lock) {
            val e = entries.firstOrNull { it.id == id } ?: return
            if (e.state != State.QUEUED) return
            e.reason = reason; e.lastInCall = inCall; e.waitHits++
            applyWaitBudgetLocked(e, reason)
            e.notBefore = System.currentTimeMillis() + cooldownMs
            persistLocked()
            RunLog.i("送达", "这条等条件（第" + e.waitHits + "次撞墙），后面的话先走 | act=" +
                id + " 原因=" + reason)
        }
        transport?.pageWorkDone("wait-done:" + id) // s114租约所有退出路径统一恢复
        notifyChanged()
        main.postDelayed({ kick("after-wait") }, 300)
    }

    private fun startAttempt(id: String, inCall: Boolean, tryPaste: Boolean,
                             probe: JSONObject, why: String) {
        val t = transport ?: return
        val e = synchronized(lock) {
            val x = entries.firstOrNull { it.id == id } ?: return@synchronized null
            if (x.state != State.QUEUED || inFlight != null) return@synchronized null
            waitSince.remove(id)
            x.state = State.SENDING; x.reason = ""; x.lastInCall = inCall
            inFlight = id; inFlightClicked = false
            persistLocked()
            x
        } ?: run { transport?.pageWorkDone("attempt-done:" + id); return }
        if (tryPaste) { pasteTriedThisCall = true; pasteTriesThisCall++; pasteTriedAt = System.currentTimeMillis() }
        // 注入期间点到附件钮可能拉起系统选文件器，那是我们点的，不是用户
        // 要的，WebCapsule 那边按这个窗口把选择器按住
        suppressChooserUntil = System.currentTimeMillis() + INJECT_TIMEOUT_MS
        RunLog.i("送达", "开始发一条 | act=" + id + " 来源=" + e.source +
            " len=" + e.wire.length + " 有图=" + e.imageName.isNotEmpty() +
            " 通话中=" + inCall + " 框=" + probe.optBoolean("composer") +
            " 入口=" + probe.optString("entry").ifEmpty { "-" } +
            " 试粘贴=" + tryPaste + " 触发=" + why + " 第" + (e.attempts + 1) + "次")
        notifyChanged()
        main.postDelayed({ injectTimeout(id) }, INJECT_TIMEOUT_MS)
        // 附件 journal 先落盘再塞文件：塞一半进程死了，输入区那份残留
        // 下次也认得出来。认领残留不是清队列，条目和文件一个都不动
        val (attachJson, ownJson) = synchronized(lock) {
            if (e.imageName.isNotEmpty()) {
                if (e.attachName.isEmpty()) {   // 旧包留下的带图条目，补齐 journal
                    e.origName = "window.jpg"
                    e.attachName = FilePolicy.wireName(e.id, e.origName)
                    e.attachMime = "image/jpeg"
                }
                if (e.attachBytes <= 0 || e.attachHash.isEmpty()) try {
                    val data = File(dir, e.imageName).readBytes()
                    e.attachBytes = data.size.toLong(); e.attachHash = sha256(data)
                } catch (x: Exception) {}
                upsertJournalLocked(e)
                persistLocked()
                RunLog.i("送达", "附件 journal 落盘了 | act=" + id + " 唯一名字=" + e.attachName +
                    " 字节=" + e.attachBytes + " 哈希=" + e.attachHash.take(12) +
                    " 类型=" + e.attachMime + " journal表=" + attachJournal.size + "条")
            }
            val attach = if (e.imageName.isEmpty()) "null" else JSONObject()
                .put("id", e.id).put("name", e.attachName).put("bytes", e.attachBytes)
                .put("mime", e.attachMime)
                .put("orig", e.origName)
                .put("isImage", FilePolicy.isImage(e.attachMime)).toString()
            attach to JSONArray(attachJournal).toString()
        }
        t.eval(SendJs.sendJs(id, e.wire, attachJson, ownJson, tryPaste)) { v ->
            // 脚本当场抛错别等超时；正常情况回 "started"，结果经桥来
            if (v == null || (v.isNotEmpty() && !v.contains("started"))) {
                RunLog.w("送达", "注入脚本没跑起来 | act=" + id + " 返回=" + (v ?: "null").take(80))
                finishAttempt(id, "failed", "inject-not-started", JSONObject())
            }
        }
    }

    private fun injectTimeout(id: String) {
        val clicked = synchronized(lock) {
            if (inFlight != id) return
            entries.firstOrNull { it.id == id }?.clickedAt ?: 0L
        }
        if (clicked > 0) {
            // journal 写了、结果没回来：当点过处理，等回执，绝不重发
            RunLog.w("送达", "注入结果没回来但 journal 在，按已点击待对账处理 | act=" + id)
            synchronized(lock) { inFlightClicked = true }
            armAckTimeout(id)
        } else {
            finishAttempt(id, "failed", "inject-timeout", JSONObject())
        }
    }

    private fun finishAttempt(id: String, phase: String, why: String, o: JSONObject) {
        var diagWhy = ""
        synchronized(lock) {
            val e = entries.firstOrNull { it.id == id }
            if (inFlight == id) { inFlight = null; inFlightClicked = false }
            if (e == null || e.state == State.DELIVERED) return@synchronized
            e.lastInCall = o.optBoolean("inCall", e.lastInCall)
            when (phase) {
                "wait" -> {
                    e.state = State.QUEUED; e.reason = why; e.waitHits++
                    // 冷却有地板：旧版没框这类冷却为零，轮询每轮撞同一条，
                    // 后面的话连试的机会都没有
                    e.notBefore = System.currentTimeMillis() + when (why) {
                        "chat-entry-no-composer" -> 20_000L   // 入口点过没出来，别连点
                        "composer-has-draft" -> 1_500L
                        "composer-has-attachment",
                        "own-attachment-stuck" -> 4_000L
                        "paste-took-image-no-composer" -> 20_000L
                        else -> 2_500L
                    }
                    if (why == "no-composer" || why == "chat-entry-no-composer")
                        diagWhy = if (e.lastInCall) "no-composer-in-call" else "no-composer"
                    RunLog.i("送达", "这条现在发不了，排队等条件，没装作发了 | act=" + id +
                        " 原因=" + why + " 第" + e.waitHits + "次撞墙 通话中=" + e.lastInCall +
                        " steps=" + o.optString("steps"))
                }
                else -> {
                    e.attempts++; e.lastError = why; e.lastErrorAt = System.currentTimeMillis()
                    if (why == "submit-not-cleared") {
                        // v50 s97:点过+补过 Enter 框里还留着全文/附件 =
                        // 没提交成功。明确转卡住明说(重发/跳过/删掉),
                        // 不无限 wait;迟到回执来了 bridgeAck 仍翻已送达。
                        e.state = State.STUCK; e.reason = why
                        RunLog.w("送达", "点了发送又补了回车,输入框还没清,这条没发出去转卡住明说 | act=" + id +
                            " steps=" + o.optString("steps"))
                    } else if (e.attempts >= MAX_FAILURES) {
                        e.state = State.STUCK; e.reason = why
                        RunLog.w("送达", "这条卡住了，试了 " + e.attempts +
                            " 次，点开气泡能重发、跳过或删掉 | act=" + id + " 原因=" + why +
                            " steps=" + o.optString("steps"))
                    } else {
                        e.state = State.QUEUED; e.reason = why
                        e.notBefore = System.currentTimeMillis() + 5_000L * e.attempts
                        RunLog.w("送达", "这条没发成，过会儿再试 | act=" + id + " 原因=" + why +
                            " 第" + e.attempts + "次 steps=" + o.optString("steps"))
                    }
                }
            }
            if (phase == "wait") applyWaitBudgetLocked(e, why) // s114 finishAttempt wait也收口
            persistLocked()
        }
        transport?.pageWorkDone("attempt-done:" + id) // s114租约统一恢复
        notifyChanged()
        if (diagWhy.isNotEmpty()) runDiag(diagWhy)
        // 卡住的挡着路就别空转；排队的冷却到了轮询自然会再踢
        main.postDelayed({ kick("after-attempt") }, 300)
    }

    private fun armAckTimeout(id: String) {
        val (clickedAt, hasImg) = synchronized(lock) {
            val e = entries.firstOrNull { it.id == id } ?: return
            e.clickedAt to e.imageName.isNotEmpty()
        }
        val budget = if (hasImg) ACK_IMG_MS else ACK_TEXT_MS
        val left = clickedAt + budget - System.currentTimeMillis()
        main.postDelayed({
            var changed = false
            synchronized(lock) {
                val e = entries.firstOrNull { it.id == id }
                if (e != null && e.state == State.SENDING && e.clickedAt == clickedAt) {
                    e.state = State.UNKNOWN; e.reason = "ack-timeout"
                    if (inFlight == id) { inFlight = null; inFlightClicked = false }
                    persistLocked(); changed = true
                    RunLog.w("送达", "等了 " + budget / 1000 +
                        " 秒没在对话里确认到这条，可能已经发了，我不会自己重发 | act=" + id +
                        " 有图=" + hasImg)
                }
            }
            if (changed) {
                transport?.pageWorkDone("ack-timeout:" + id)
                notifyChanged(); kick("after-unknown")
                listOf(3_000L, 6_000L, 10_000L).forEach { d ->
                    main.postDelayed({ reconcile(id) { } }, d) } // s114自动对账
            }
        }, left.coerceAtLeast(0))
    }

    private fun setWait(id: String, reason: String, inCall: Boolean, log: Boolean) {
        var changed = false; var stuck = false
        synchronized(lock) {
            val e = entries.firstOrNull { it.id == id } ?: return
            if (e.state == State.QUEUED) {
                if (e.reason != reason || e.lastInCall != inCall) {
                    e.reason = reason; e.lastInCall = inCall; changed = true
                    if (log) RunLog.i("送达", "排队中，" + humanReason(reason, inCall) +
                        " | act=" + id + " 原因=" + reason)
                }
                stuck = applyWaitBudgetLocked(e, reason) // s114 gate路径也收口(锁屏豁免)
                if (changed || stuck) persistLocked()
            }
        }
        if (changed || stuck) notifyChanged()
        if (stuck) main.postDelayed({ kick("after-gate-stuck") }, 300)
    }

    // ---------- 页面桥（WebCapsule 的 JavascriptInterface 转发到这里） ----------

    /**
     * 点发送之前的 journal，桥线程上同步落盘。回 "ok" 页面才许点。
     * 这是整个队列最要紧的一次写盘，不走后台队列、不攒批。
     */
    fun bridgeJournal(id: String, baselineJson: String): String {
        synchronized(lock) {
            val e = entries.firstOrNull { it.id == id } ?: return "fail:no-entry"
            e.baseline = try { JSONArray(baselineJson) } catch (x: Exception) { JSONArray() }
            e.clickedAt = System.currentTimeMillis()
            e.state = State.SENDING
            if (!persistLocked()) { e.clickedAt = 0; return "fail:persist" }
            RunLog.i("送达", "点发送前的 journal 落盘了 | act=" + id +
                " 基线消息=" + e.baseline.length())
            return "ok"
        }
    }

    fun bridgeAttempt(id: String, json: String) {
        val o = try { JSONObject(json) } catch (e: Exception) { JSONObject() }
        val phase = o.optString("phase"); val why = o.optString("why")
        if (phase == "clicked") {
            synchronized(lock) {
                if (inFlight == id) inFlightClicked = true
                entries.firstOrNull { it.id == id }?.let {
                    it.lastInCall = o.optBoolean("inCall", it.lastInCall); persistLocked()
                }
            }
            // 点了不算送达，日志也这么写。框空没空、附件怎么进的都在 steps 里
            RunLog.i("送达", "发送钮点下去了，等对话里出现这条才算数 | act=" + id +
                " 走法=" + o.optString("via") + " 钮=" + why +
                " 图=" + o.optString("imgHow") + "/" + o.optString("imgReady") +
                " 耗时=" + o.optLong("ms") + "ms steps=" + o.optString("steps"))
            notifyChanged()
            armAckTimeout(id)
        } else {
            finishAttempt(id, phase.ifEmpty { "failed" }, why.ifEmpty { "unknown-phase" }, o)
        }
    }

    /**
     * 回执。按发送号查持久表，迟到的、未知之后的、重启之后的都认，
     * 不再像旧版那样找不到回调就扔掉。
     */
    fun bridgeAck(id: String, json: String) {
        val o = try { JSONObject(json) } catch (e: Exception) { return }
        var kickAfter = false
        synchronized(lock) {
            val e = entries.firstOrNull { it.id == id } ?: run {
                RunLog.i("送达", "收到一条没人认领的回执，条目可能被删了 | act=" + id); return
            }
            val img = o.optJSONObject("img") ?: JSONObject()
            when (o.optString("kind")) {
                "provisional" -> {
                    // 乐观消息画出来了,不算送达。气泡明说在等官网确认,
                    // 音效和「已送达」都不许跑在这一步前面
                    if (e.state == State.SENDING) e.reason = "provisional"
                    RunLog.i("送达", "页面把这条画出来了,等官网确认才算送达 | act=" + id +
                        " 等了=" + o.optLong("waitedMs") + "ms")
                }
                "text" -> {
                    val was = e.state
                    e.state = State.DELIVERED; e.reason = ""
                    e.ackMsgHash = o.optString("msgHash")
                    e.deliveredAt = System.currentTimeMillis()
                    if (e.imageName.isNotEmpty())
                        e.imgState = if ((img.optInt("n") > 0 && img.optInt("nw") > 0) ||
                                o.optBoolean("attachInMsg"))
                            ImgState.CONFIRMED else ImgState.WAITING
                    lastDeliveredId = id
                    if (inFlight == id) { inFlight = null; inFlightClicked = false; kickAfter = true }
                    // 相位进「在想」也只认回执，旧版点到钮就点亮是假回显的一半
                    NailongPhase.textSentAt = System.currentTimeMillis()
                    RunLog.i("送达", "这条真进对话了，新消息带着它的尾巴 | act=" + id +
                        " 之前=" + was + " 新消息hash=" + e.ackMsgHash +
                        " 消息len=" + o.optInt("len") + " 正文hash旁证=" + o.optString("hash") +
                        " 图=" + img.optInt("n") + "张/nw" + img.optInt("nw") + "/" + img.optString("kinds") +
                        " 确认证据=" + o.optString("confirm") +
                        " 入队到确认=" + (System.currentTimeMillis() - e.createdAt) + "ms" +
                        " 等回执=" + o.optLong("waitedMs") + "ms")
                    val struct = o.optString("struct")
                    if (struct.isNotEmpty())
                        RunLog.i("送达", "新消息子结构（附件挂在哪层看这行） | act=" + id + " " + struct)
                    pruneLocked()
                }
                "img" -> {
                    e.imgState = ImgState.CONFIRMED
                    RunLog.i("送达", "图也确认到了 | act=" + id + " 图=" + img.optInt("n") +
                        "张/nw" + img.optInt("nw") + "/" + img.optString("kinds"))
                }
                "img-missing" -> {
                    e.imgState = ImgState.MISSING
                    RunLog.w("送达", "文字到了，但等了 30 秒图没在消息里出现，气泡会明说 | act=" + id +
                        " 图=" + img.optInt("n") + "张")
                }
            }
            persistLocked()
        }
        notifyChanged()
        // 回执到手当场滚网页并校验，不等用户开网页。图还在等确认的条目
        // 页面先别退回去，img/img-missing 那段还要用它
        val kind = o.optString("kind")
        if (kind == "text") {
            val imgWaiting = synchronized(lock) {
                entries.firstOrNull { it.id == id }?.let {
                    it.imgState == ImgState.WAITING
                } ?: false
            }
            scrollToTail(id, if (imgWaiting) "ack-keep-wake" else if (kickAfter) "ack" else "ack-late")
        }
        if (kind == "img" || kind == "img-missing") transport?.pageWorkDone("img-ack:" + id)
        if (kickAfter) kick("after-ack")
    }

    private fun upsertJournalLocked(e: Entry) {
        val o = JSONObject().put("id", e.id).put("name", e.attachName)
            .put("bytes", e.attachBytes).put("hash", e.attachHash)
            .put("mime", e.attachMime).put("blobs", e.attachBlobs)
            .put("at", System.currentTimeMillis())
        attachJournal.removeAll { it.optString("id") == e.id }
        attachJournal.add(o)
        while (attachJournal.size > 50) attachJournal.removeAt(0)
    }

    /** 预览的 blob 回报，当场落 journal。这条发一半死了，残留也认得出。 */
    fun bridgeAttachSeen(id: String, json: String) {
        val arr = try { JSONArray(json) } catch (e: Exception) { return }
        synchronized(lock) {
            val e = entries.firstOrNull { it.id == id } ?: return
            val have = (0 until e.attachBlobs.length()).map { e.attachBlobs.optString(it) }.toHashSet()
            for (i in 0 until arr.length()) {
                val b = arr.optString(i)
                if (b.startsWith("blob:") && have.add(b)) e.attachBlobs.put(b)
            }
            if (e.attachName.isNotEmpty()) upsertJournalLocked(e)
            persistLocked()
            RunLog.i("送达", "附件预览的 blob 记进 journal 了 | act=" + id +
                " 共" + e.attachBlobs.length() + "个")
        }
    }

    /**
     * 一键清理输入区附件。只在用户亲手点时走——自动流程认不出的东西
     * 当用户的，动不动它用户说了算。清完立刻踢队列。
     */
    fun clearComposerAttachments(cb: (String) -> Unit) {
        val t = transport ?: run { cb("官网页面还没起来，没法清。"); return }
        t.wakePage("clear-attach") { _ ->
            main.postDelayed({ t.pageWorkDone("clear-attach") }, 5_000) // eval不回话也恢复租约
            t.eval(SendJs.CLEAR_ATTACH_JS) { v ->
                t.pageWorkDone("clear-attach") // s114清理完统一恢复租约
                val o = try { JSONObject(v ?: "{}") } catch (e: Exception) { JSONObject() }
                RunLog.i("送达", "你点了一键清理输入区附件 | 结果=" + o.toString().take(160))
                // 堵着的条目冷却清掉、撞墙次数清零，当场重试
                synchronized(lock) {
                    for (e in entries) if (e.state == State.QUEUED &&
                        (e.reason == "composer-has-attachment" ||
                            e.reason == "own-attachment-stuck")) {
                        e.notBefore = 0; e.waitHits = 0; e.reason = ""
                    }
                    persistLocked()
                }
                notifyChanged()
                main.postDelayed({ kick("after-clear-attach") }, 500)
                cb(if (o.optBoolean("ok"))
                    "输入区里的附件清掉了（点了 " + o.optInt("clicked") + " 个移除钮），我接着发队列。"
                    else "没找到输入框，没清成。网页露出来的时候你也能亲手点附件上的移除。")
            }
        }
    }

    /**
     * 送达之后滚网页对话到底并校验尾巴在视口（第 3 段）。送达不等于
     * 同步，s1 就是字进了 DOM、用户在网页里看不到。页面在场或正被
     * 唤醒着都当场滚；校验没过 500ms 后再滚一次（虚拟列表挂载要时间），
     * 两次的数字都进日志。屏外滚完才让页面退回去。
     */
    fun scrollToTail(id: String, why: String, attempt: Int = 1) {
        val t = transport ?: return
        t.eval(SendJs.scrollJs(id)) { v ->
            val o = try { JSONObject(v ?: "{}") } catch (e: Exception) { JSONObject() }
            RunLog.i("送达", "网页滚对话到底并校验 | act=" + id + " 触发=" + why +
                " 第" + attempt + "次 找到=" + o.optBoolean("found") +
                " 在视口=" + o.optBoolean("inView") + " 滚了" + o.optInt("scrolled") +
                "个容器 消息=" + o.optInt("msgs") + " top=" + o.optInt("top") +
                " bottom=" + o.optInt("bottom") + "/" + o.optInt("h") +
                " vis=" + o.optString("vis"))
            if (!o.optBoolean("inView") && attempt == 1)
                main.postDelayed({ scrollToTail(id, why, 2) }, 500)
            else if (why == "ack") t.pageWorkDone("scroll:" + id)
        }
    }

    /** 网页露出滚到真底部。旧版只滚到最后送达的那条,后面新来的几条
     *  全在视口下面(2026-12-21 真机「4条消息」)。虚拟列表要滚到底才
     *  挂新条,所以隔着滚三次,离底多少进日志。 */
    private var scrollGen = 0
    /** 你上手翻了,自动滚底这一代作废,不跟你抢屏幕。 */
    fun onWebTouched() { scrollGen++; suppressChooserUntil = 0L } // user touch: web + upload must open
    fun onWebRevealed() {
        val t = transport ?: return
        val gen = ++scrollGen
        // 虚拟列表要滚到底才挂最后几条,所以连滚;但读 remain 判收敛,
        // 到底就停,最多5次,你触摸就作废这一代(五板斧05纠偏6)
        fun step(n: Int) {
            if (gen != scrollGen || n > 5) return
            t.eval(SendJs.SCROLL_BOTTOM_JS) { v ->
                val o = try { JSONObject(v ?: "{}") } catch (e: Exception) { JSONObject() }
                val done = ScrollConverge.done(o.optString("scroller").isNotEmpty(),
                    o.optInt("remain", -1), o.optInt("lastGap", -9999))
                RunLog.i("送达", "网页露出滚真底部 第" + n + "次 到底=" + done + " " +
                    (v ?: "无回话").take(180))
                if (gen == scrollGen && !done && n < 5)
                    main.postDelayed({ step(n + 1) }, 450)
            }
        }
        main.postDelayed({ step(1) }, 180)
    }

    /** 截图按发送号拉取，全局图片槽拆掉了，两次发送挨得近也不会串图。 */
    /** Chunked file bridge: JS pulls 3MB slices, big files stream
     *  into a Blob without one giant base64 string. */
    fun bridgeFileChunk(id: String, offset: Long, len: Int): String {
        val name = synchronized(lock) { entries.firstOrNull { it.id == id }?.imageName ?: "" }
        if (name.isEmpty()) return ""
        return try {
            java.io.RandomAccessFile(File(dir, name), "r").use { raf ->
                if (offset >= raf.length()) return ""
                raf.seek(offset)
                val n = minOf(len.toLong(), raf.length() - offset).toInt()
                val buf = ByteArray(n); raf.readFully(buf)
                Base64.encodeToString(buf, Base64.NO_WRAP)
            }
        } catch (e: Exception) { "" }
    }

    fun bridgeImage(id: String): String {
        val name = synchronized(lock) { entries.firstOrNull { it.id == id }?.imageName ?: "" }
        if (name.isEmpty()) return ""
        return try {
            Base64.encodeToString(File(dir, name).readBytes(), Base64.NO_WRAP)
        } catch (e: Exception) { "" }
    }

    fun fileChooserSuppressed(): Boolean = System.currentTimeMillis() < suppressChooserUntil

    // ---------- 对账与诊断 ----------

    fun reconcile(id: String, cb: (Boolean) -> Unit) {
        val t = transport ?: run { cb(false); return }
        val baseline = synchronized(lock) {
            entries.firstOrNull { it.id == id }?.baseline?.toString() ?: "[]"
        }
        t.eval(SendJs.reconcileJs(id, baseline)) { v ->
            val o = try { JSONObject(v ?: "{}") } catch (e: Exception) { JSONObject() }
            val found = o.optBoolean("found")
            if (found) {
                synchronized(lock) {
                    entries.firstOrNull { it.id == id }?.let { e ->
                        val img = o.optJSONObject("img") ?: JSONObject()
                        e.state = State.DELIVERED; e.reason = ""
                        e.ackMsgHash = o.optString("msgHash")
                        if (e.deliveredAt == 0L) e.deliveredAt = System.currentTimeMillis()
                        if (e.imageName.isNotEmpty())
                            e.imgState = if ((img.optInt("n") > 0 && img.optInt("nw") > 0) ||
                                    o.optBoolean("attachInMsg"))
                                ImgState.CONFIRMED else ImgState.MISSING
                        if (inFlight == id) { inFlight = null; inFlightClicked = false }
                        persistLocked()
                    }
                }
                RunLog.i("送达", "对账查到了，这条在对话里 | act=" + id +
                    " 在基线里=" + o.optBoolean("inBaseline") + " 对话消息=" + o.optInt("msgs"))
                lastDeliveredId = id
                notifyChanged()
                scrollToTail(id, "reconcile")
            } else {
                RunLog.i("送达", "对账没查到这条（对话里现在挂着 " + o.optInt("msgs") +
                    " 条消息，虚拟滚动没挂出来的看不到） | act=" + id)
            }
            cb(found)
        }
    }

    private fun reinstallPending(why: String) {
        val t = transport ?: return
        val arr = JSONArray()
        synchronized(lock) {
            for (e in entries) {
                if (e.clickedAt > 0 && (e.state == State.SENDING || e.state == State.UNKNOWN)) {
                    arr.put(JSONObject().put("id", e.id).put("baseline", e.baseline)
                        .put("hasImg", e.imageName.isNotEmpty() && FilePolicy.isImage(e.attachMime))
                        .put("hasAttach", e.imageName.isNotEmpty())
                        .put("attachName", e.attachName).put("origName", e.origName)
                        .put("clickedAt", e.clickedAt))
                }
            }
        }
        if (arr.length() == 0) return
        t.eval(SendJs.pendingInstallJs(arr.toString())) { v ->
            RunLog.i("送达", "待确认表重新注入页面 | 原因=" + why + " 条数=" + arr.length() +
                " 返回=" + (v ?: "null").take(40))
        }
    }

    /**
     * 诊断探针：同一种情况两分钟内只跑一次，手动按钮传 force。
     * 原文按行进日志，这就是定案里说的「探针原文拿到之前不许动发送
     * 逻辑」的那份原文——这版先把探针和队列一起上，入口标签表是
     * 先验的，原文回来再收窄。
     */
    fun runDiag(why: String, force: Boolean = false) {
        val t = transport ?: return
        val now = System.currentTimeMillis()
        synchronized(lock) {
            if (!force && now - (diagAt[why] ?: 0L) < 120_000) return
            diagAt[why] = now
        }
        t.eval(SendJs.DIAG_JS) { v ->
            if (v.isNullOrEmpty()) {
                RunLog.w("送达", "诊断探针没跑出东西 | 触发=" + why); return@eval
            }
            RunLog.i("送达", "诊断探针原文开始 | 触发=" + why)
            v.lines().forEach { line -> if (line.isNotBlank()) RunLog.i("送达", "diag " + line) }
            RunLog.i("送达", "诊断探针原文结束 | 触发=" + why)
        }
    }

    // ---------- 气泡与人话 ----------

    fun bubbles(): List<Bubble> = synchronized(lock) { entries.map { bubbleLocked(it) } }

    private fun bubbleLocked(e: Entry): Bubble {
        val human = when (e.state) {
            State.QUEUED -> when {
                e.reason.isEmpty() -> "排队中"
                // 卡住原因上屏，撞了几次也说清；后面的话不会陪着等
                // v41:内部队列话不外露(s46)。只说用户能懂/能做的
                e.reason == "composer-has-draft" -> "等你发完输入框里的话，我再发这条"
                e.reason == "locked" -> "锁屏中，先解锁我再发这条"
                e.reason == "composer-has-attachment" || e.reason == "own-attachment-stuck" ->
                    "输入框里有附件挡着，点下面清理就能接着发"
                else -> "排队中：" + humanReason(e.reason.removePrefix("wait-timeout:"), e.lastInCall)
            }
            State.SENDING -> when {
                e.reason == "provisional" -> "发送中…" // v45 s58 内部话不外露
                e.clickedAt > 0 -> "发送中…"
                else -> "发送中"
            }
            State.DELIVERED -> when (e.imgState) {
                ImgState.WAITING -> if (e.source == Source.FILE &&
                        !FilePolicy.isImage(e.attachMime))
                    "已送达 · 文件挂没挂上我没单独确认到，网页里能看见它才算全到"
                    else "已送达 · 图还在传"
                ImgState.MISSING -> "文字已送达 · 附件没能确认到，奶龙这次可能只看得到文字"
                else -> "已送达"
            }
            State.UNKNOWN -> "还没确认送到，正在自动对账（不会重复发）"
            State.STUCK -> "没发出去：" + humanReason(e.reason.removePrefix("wait-timeout:"), e.lastInCall) + "，点开能重发、跳过或删掉"
        }
        return Bubble(
            id = e.id, source = e.source, display = e.display, state = e.state,
            reason = e.reason, human = human, createdAt = e.createdAt, shotAt = e.shotAt,
            // s168视频卡:海报缩略图进对话流;图照旧,文档靠名字大小
            imageFile = when {
                e.thumbName.isNotEmpty() -> File(dir, e.thumbName)
                e.imageName.isEmpty() ||
                    (e.attachMime.isNotEmpty() && !FilePolicy.isImage(e.attachMime)) -> null
                else -> File(dir, e.imageName)
            },
            videoFile = if (FilePolicy.isVideo(e.attachMime) && e.imageName.isNotEmpty())
                File(dir, e.imageName) else null,
            durationMs = e.durationMs, attachBytes = e.attachBytes,
            isVideo = FilePolicy.isVideo(e.attachMime),
            attachMime = e.attachMime, origName = e.origName,
            imgState = e.imgState, attempts = e.attempts,
            canRetry = e.state == State.UNKNOWN || e.state == State.STUCK,
            canSkip = e.state == State.STUCK && !e.skipped,
            canDelete = e.state != State.DELIVERED,
            canClearAttachment = (e.state == State.QUEUED || e.state == State.STUCK) &&
                (e.reason == "composer-has-attachment" || e.reason == "own-attachment-stuck")
        )
    }

    private fun humanReason(reason: String, inCall: Boolean): String = when {
        reason == "no-composer" && inCall -> "通话界面这会儿没输入框，出来我立刻发"
        reason == "no-composer" -> "官网页面里还没找到输入框"
        reason == "chat-entry-disabled" -> "通话界面的聊天入口是灰的"
        reason == "chat-entry-no-composer" -> "点开了聊天入口，输入框还是没出来"
        reason == "paste-took-image-no-composer" -> "页面收了粘贴但没给发送钮"
        reason == "composer-has-draft" -> "官网输入框里有你没发的话，我没动它"
        reason == "locked" -> "锁屏中，先解锁再发"
        reason == "composer-has-attachment" ->
            "官网输入区里挂着我认不出的附件（自己的残留我已经先认领过了），我没敢动它，你点下面的一键清理我就清掉接着发"
        reason == "own-attachment-stuck" ->
            "我自己上次留下的附件点不掉，堵在输入区里，你点下面的一键清理，或者开网页亲手移除"
        reason == "file-not-attached" -> "文件塞不进官网输入区（它可能不收这个类型）"
        reason == "probe-err" -> "页面探针没跑出来"
        reason == "dialing" -> "等通话接通"
        reason == "send-not-ready" -> "官网页面还没露出就绪（可见/焦点/输入框没齐），我没盲发"
        reason == "no-webview" -> "官网页面还没起来"
        reason.startsWith("page-") -> "等官网页面恢复（" + reason.removePrefix("page-") + "）"
        reason == "img-not-attached" -> "截图附不上"
        reason == "img-bridge-empty" -> "截图文件读不出来"
        reason == "insert-failed" || reason == "insert-unstable" -> "文字塞不进官网输入框"
        reason == "send-button-not-found" -> "输入框旁边没认出发送钮"
        reason == "send-button-disabled" -> "发送钮一直是灰的"
        reason == "submit-not-cleared" -> "点了发送输入框还没清，没发出去"
        reason == "journal-failed" -> "发送前的记录没写上盘，我没敢点"
        reason.startsWith("inject") -> "注入脚本没跑完"
        reason == "err" -> "页面脚本出错"
        else -> reason
    }

    // ---------- 落盘 ----------

    private fun newEntry(source: Source, display: String, body: String,
                         imageName: String, shotAt: Long): Entry? {
        if (dir == null) return null
        seq++
        val id = "s" + seq
        val now = System.currentTimeMillis()
        // 看得见的尾巴：排队久了的截图本来就该带时间，它对用户和奶龙
        // 都有用，不是暗记。发送号全队列单调递增，删过的号也不复用。
        val tail = "\n\n（长按页 " + clock(now) +
            (if (shotAt > 0) " · 截图 " + clock(shotAt) else "") + " · " + id + "）"
        val e = Entry(id, source, display, body + tail, imageName, now, shotAt)
        entries.add(e)
        if (!persistLocked()) { entries.remove(e); return null }
        return e
    }

    private fun pruneLocked() {
        val delivered = entries.filter { it.state == State.DELIVERED }
        if (delivered.size <= KEEP_DELIVERED) return
        delivered.take(delivered.size - KEEP_DELIVERED).forEach { e ->
            if (e.imageName.isNotEmpty())
                try { File(dir, e.imageName).delete() } catch (x: Exception) {}
            entries.remove(e)
        }
    }

    /** 原子写：临时文件写完 fsync 再改名，半路死了也不会留半个 JSON。 */
    private fun persistLocked(): Boolean {
        val d = dir ?: return false
        return try {
            val root = JSONObject().put("seq", seq)
            val arr = JSONArray()
            for (e in entries) {
                arr.put(JSONObject()
                    .put("id", e.id).put("source", e.source.name)
                    .put("display", e.display).put("wire", e.wire)
                    .put("image", e.imageName).put("createdAt", e.createdAt)
                    .put("shotAt", e.shotAt).put("state", e.state.name)
                    .put("reason", e.reason).put("lastInCall", e.lastInCall)
                    .put("attempts", e.attempts).put("lastError", e.lastError)
                    .put("lastErrorAt", e.lastErrorAt).put("clickedAt", e.clickedAt)
                    .put("baseline", e.baseline).put("ackMsgHash", e.ackMsgHash)
                    .put("deliveredAt", e.deliveredAt).put("imgState", e.imgState.name)
                    .put("skipped", e.skipped).put("waitHits", e.waitHits)
                    .put("attachName", e.attachName).put("attachMime", e.attachMime)
                    .put("attachBytes", e.attachBytes).put("attachHash", e.attachHash)
                    .put("attachBlobs", e.attachBlobs).put("origName", e.origName)
                    .put("thumbName", e.thumbName).put("durationMs", e.durationMs))
            }
            root.put("entries", arr)
            root.put("attachJournal", JSONArray(attachJournal))
            val tmp = File(d, "queue.json.tmp")
            FileOutputStream(tmp).use { it.write(root.toString().toByteArray()); it.fd.sync() }
            tmp.renameTo(File(d, "queue.json"))
        } catch (e: Exception) {
            RunLog.w("送达", "队列落盘失败 | " + e.javaClass.simpleName)
            false
        }
    }

    private fun load() {
        val f = File(dir, "queue.json")
        if (!f.exists()) return
        try {
            val root = JSONObject(f.readText())
            seq = root.optInt("seq")
            val arr = root.optJSONArray("entries") ?: JSONArray()
            val jr = root.optJSONArray("attachJournal") ?: JSONArray()
            for (i in 0 until jr.length()) jr.optJSONObject(i)?.let { attachJournal.add(it) }
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val e = Entry(
                    o.optString("id"),
                    runCatching { Source.valueOf(o.optString("source")) }.getOrDefault(Source.TYPED),
                    o.optString("display"), o.optString("wire"),
                    o.optString("image"), o.optLong("createdAt"), o.optLong("shotAt"))
                e.state = runCatching { State.valueOf(o.optString("state")) }.getOrDefault(State.QUEUED)
                e.reason = o.optString("reason"); e.lastInCall = o.optBoolean("lastInCall")
                e.attempts = o.optInt("attempts"); e.lastError = o.optString("lastError")
                e.lastErrorAt = o.optLong("lastErrorAt"); e.clickedAt = o.optLong("clickedAt")
                e.baseline = o.optJSONArray("baseline") ?: JSONArray()
                e.ackMsgHash = o.optString("ackMsgHash"); e.deliveredAt = o.optLong("deliveredAt")
                e.imgState = runCatching { ImgState.valueOf(o.optString("imgState")) }.getOrDefault(ImgState.NONE)
                e.skipped = o.optBoolean("skipped"); e.waitHits = o.optInt("waitHits")
                e.attachName = o.optString("attachName"); e.attachMime = o.optString("attachMime")
                e.attachBytes = o.optLong("attachBytes"); e.attachHash = o.optString("attachHash")
                e.attachBlobs = o.optJSONArray("attachBlobs") ?: JSONArray()
                e.origName = o.optString("origName")
                e.thumbName = o.optString("thumbName"); e.durationMs = o.optLong("durationMs")
                // 图文件没了就别假装还有：带图条目降成卡住，让用户决定
                if (e.imageName.isNotEmpty() && !File(dir, e.imageName).exists() &&
                    e.state != State.DELIVERED) {
                    e.imageName = ""; e.state = State.STUCK; e.reason = "img-bridge-empty"
                }
                if (e.id.isNotEmpty()) entries.add(e)
            }
        } catch (e: Exception) {
            // 读不出来就把坏文件留档，别静默清掉用户的队列
            try { f.renameTo(File(dir, "queue-bad-" + System.currentTimeMillis() + ".json")) }
            catch (x: Exception) {}
            RunLog.w("送达", "队列文件读不出来，原文件留档了 | " + e.javaClass.simpleName)
        }
    }

    private fun notifyChanged() {
        val l = listener ?: return
        val snapshot = bubbles()
        main.post { l(snapshot) }
    }

    private fun clock(at: Long): String =
        SimpleDateFormat("HH:mm:ss", Locale.CHINA).format(Date(at))

    private fun salted(s: String): String = try {
        MessageDigest.getInstance("SHA-256").digest((salt + s).toByteArray())
            .take(4).joinToString("") { "%02x".format(it) }
    } catch (e: Exception) { "-" }

    private fun jpegOf(bmp: Bitmap, crop: Rect?, png: Boolean = false): ByteArray {
        var src = bmp
        // s161异形蒙版图已是crop尺寸,不二次裁
        if (crop != null && !(bmp.width == crop.width() && bmp.height == crop.height())) {
            val r = Rect(crop)
            if (r.intersect(0, 0, bmp.width, bmp.height) && r.width() > 8 && r.height() > 8)
                src = Bitmap.createBitmap(bmp, r.left, r.top, r.width(), r.height())
        }
        if (src.width > 1080) {
            val nh = (src.height.toFloat() * 1080 / src.width).toInt().coerceAtLeast(1)
            src = Bitmap.createScaledBitmap(src, 1080, nh, true)
        }
        val out = ByteArrayOutputStream()
        src.compress(if (png) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG, 82, out)
        return out.toByteArray()
    }
}
