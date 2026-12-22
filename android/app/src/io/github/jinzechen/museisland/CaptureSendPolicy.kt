package io.github.jinzechen.museisland

/**
 * 第 3 段的纯逻辑：捕获对账、圈选取消手势、发送队列选队头、附件放行。
 *
 * 跟 Surface.kt 一个规矩，这个文件故意不碰 Android。s7 那种「日志页的
 * 图配 QQ 的字」、s3 那种「带图条撞墙五分钟、纯文字陪着等」，病都在
 * 判定上不在窗口上，判定抽出来桩测就能编译源码原文真跑，不用等真机
 * 才发现逻辑写反了。窗口、截图、WebView 的实情由调用方喂进来。
 */

/**
 * 图和控件树是不是同一屏同一刻（03 报告第 4 节的验收口径）。
 *
 * 旧写法是新树为空就保留全局槽里的旧树，发送时随手抓两份缓存拼一起，
 * s7 就这么来的。现在一次捕获里图、树、包名、时刻绑成一个对象，进
 * 对象之前先过这一关：对不上就丢控件树只发图并明说，绝不拿旧树凑数。
 *
 * 自家界面二选一，定死在这里：**只发图，不读自家的树。** 无障碍扫树
 * 本来就排除自家包名（TreeDiag），对着日志页圈选时它会选到底下别的
 * App，硬读自家树还要另开一条不排除自己的扫法，收益小、串帧面大。
 * 用户圈App 自己的页面，图本身足够看，文字缺席的原因写进消息里。
 */
object CapturePolicy {
    /** 截图和扫树开始时刻差超过这个数，就不算同一刻。扫树排在单线程
     *  后台队列里，唤醒的树还堵着时它可能晚到好几秒——那时候屏幕早
     *  不是图里那一屏了，宁可丢树。 */
    const val MAX_TREE_SKEW_MS = 2_500L

    data class Verdict(
        val keepTree: Boolean,
        val reason: String,       // 丢树的人话原因，进消息和日志；留树时为空
        val retryable: Boolean    // 错位类值得重取一次；自家界面重取也一样
    )

    /**
     * [prePkg] 是截图前一刻的最上层应用，[topPkg] 是截图后扫树时看到的
     * 最上层应用，[treePkg] 是控件树实际读的那个包。三者要指向同一屏：
     * 前后最上层变了，说明截图和扫树之间用户切了应用；树读的不是最上
     * 层，说明扫树选了底下那层（s7 的确切机制）。
     */
    fun judge(prePkgIn: String, topPkgIn: String, treePkg: String, ownPkg: String,
              shotAt: Long, treeAt: Long, nodeCount: Int, nodesInBounds: Int,
              ownPresent: Boolean = false): Verdict {
        // appPage 在场是否决票(纠偏2):窗口表漏了自家、却枚举到
        // 底下 App 时,图是助手页、字是底下 App 的,s7 原样复活。自家页
        // 报到在场,最上层和截前都按自家算,树非自家照丢
        val topPkg = if (ownPresent) ownPkg else topPkgIn
        val prePkg = if (ownPresent) ownPkg else prePkgIn
        if (topPkg.isEmpty())
            return Verdict(false, "没认出这一屏是哪个应用，控件文字我没带，免得配错屏", true)
        if (topPkg == ownPkg && treePkg.isNotEmpty() && treePkg != ownPkg)
            return Verdict(false, "这一屏是App 自己的页面,控件树却读了底下那层($treePkg)," +
                "图字对不上,我丢了文字只发图", false)
        // 自家页面读自家的树( s13:主页被说成没认出来,字也没带)。
        // 对账照旧:树必须是自家包名,底下那层永远不许凑数
        if (prePkg.isNotEmpty() && prePkg != topPkg)
            return Verdict(false, "截图和读控件之间屏幕换了应用（$prePkg → $topPkg），" +
                "文字跟图不是同一屏，我丢了文字只发图", true)
        if (treePkg.isNotEmpty() && treePkg != topPkg)
            return Verdict(false, "控件树读到的是底下那层（$treePkg），眼前这一屏是 $topPkg，" +
                "图字对不上，我丢了文字只发图", true)
        if (treeAt > 0 && kotlin.math.abs(treeAt - shotAt) > MAX_TREE_SKEW_MS)
            return Verdict(false, "控件树比截图晚了 " +
                (kotlin.math.abs(treeAt - shotAt) / 1000) +
                " 秒，不算同一刻，我丢了文字只发图", true)
        if (nodeCount > 0 && nodesInBounds == 0)
            return Verdict(false, "读到的控件坐标全在截图外面，这棵树不是这一屏的，我丢了文字只发图", true)
        return Verdict(true, "", false)
    }
}

/**
 * 圈选取消手势（用户定的：取消键不要存在，左滑、右滑、上滑任一去取消）。
 *
 * 判定和画圈共用一次轨迹，不写两套监听互相打架（01 简报第 2 节）。
 * 取消是一记快速直甩，画圈是一条弯路，分开它俩靠三样：位移够远、速度
 * 够快、轨迹够直（路程和位移接近）。横向甩还要么从边缘带起手，要么
 * 快得明显不是在画下划线；上滑认任意位置的快速上甩，底部那块是系统
 * 的，不要求贴底起手。方向和常量全在这一处，真机手感不对只改这里。
 */
object CropGestures {
    const val EDGE_BAND_DP = 32f        // 圈选态没有网页抢触摸，起手带放宽到边缘内 32dp
    const val MIN_DIST_DP = 72f         // 甩出去至少这么远
    const val MIN_SPEED_DP_S = 550f     // 边缘起手/上滑的速度地板
    const val FAST_SPEED_DP_S = 950f    // 不在边缘的横向甩要这么快才算取消，不误杀下划线
    const val MAX_BEND = 1.28f          // 路程/位移上限：超过就是在画弯，不是甩
    const val AXIS_RATIO = 1.8f         // 主轴要压过副轴，斜着甩不算

    enum class Cancel { SWIPE_LEFT, SWIPE_RIGHT, SWIPE_UP }

    /**
     * 一次触摸的轨迹摘要，单位 dp。坐标是 View 坐标（原点左上），
     * [pathDp] 是整条轨迹的路程，[durationMs] 是按下到松手。
     * 返回 null 就是正常画圈，松手即传那条路接着走。
     */
    fun cancelOf(startXDp: Float, startYDp: Float, dxDp: Float, dyDp: Float,
                 pathDp: Float, durationMs: Long, widthDp: Float): Cancel? {
        val dist = kotlin.math.hypot(dxDp, dyDp)
        if (dist < MIN_DIST_DP) return null
        if (durationMs <= 0) return null
        if (pathDp > dist * MAX_BEND) return null        // 弯路是在画圈
        val speed = dist / durationMs * 1000f
        val horizontal = kotlin.math.abs(dxDp) >= AXIS_RATIO * kotlin.math.abs(dyDp)
        val vertical = kotlin.math.abs(dyDp) >= AXIS_RATIO * kotlin.math.abs(dxDp)
        if (vertical && dyDp < 0 && speed >= MIN_SPEED_DP_S) return Cancel.SWIPE_UP
        if (!horizontal) return null
        // 横向：从对应边缘带起手的速度地板低一点（左边缘右滑、右边缘左滑
        // 是安卓的通用预期），屏中间的横向甩要明显更快
        val fromEdge = (dxDp > 0 && startXDp <= EDGE_BAND_DP) ||
            (dxDp < 0 && startXDp >= widthDp - EDGE_BAND_DP)
        val need = if (fromEdge) MIN_SPEED_DP_S else FAST_SPEED_DP_S
        if (speed < need) return null
        return if (dxDp > 0) Cancel.SWIPE_RIGHT else Cancel.SWIPE_LEFT
    }
}

/**
 * 发送队列选下一条（03 报告第 5 节：等条件的条目撞墙 N 次让出队头）。
 *
 * 旧写法从头扫，卡住的挡路、第一条 QUEUED 就发它、它在冷却里就整队
 * 空等，s3 每 4.5 秒撞一次墙，纯文字的 s4 永远轮不到。现在三条规矩：
 * 1. 冷却中的条目跳过不空等——队头等条件时，后面的话当场就能走，
 *    这是「纯文字 10 秒内先走」真正靠的那一条。
 * 2. 撞墙满 [YIELD_HITS] 次的条目让位：它和没撞过墙的条目同时就绪
 *    时，先发没撞过的；全队都撞过墙就按原顺序，谁也不饿死。
 * 3. 卡住（STUCK）不再挡路。它已经自己试满三次了，后面的话不该陪着
 *    等用户点跳过；气泡上的重发/删掉还在，跳过键留着当「别再提了」。
 */
object QueuePolicy {
    const val YIELD_HITS = 2

    data class Item(val id: String, val state: String, val notBefore: Long,
                    val waitHits: Int)

    /** 返回下一条该发的 id，没有就绪的返回 null。顺序就是入队顺序。 */
    fun pick(items: List<Item>, now: Long): String? {
        val ready = items.filter { it.state == "QUEUED" && it.notBefore <= now }
        if (ready.isEmpty()) return null
        return (ready.firstOrNull { it.waitHits < YIELD_HITS } ?: ready.first()).id
    }
}

/**
 * 加号选文件的放行规矩。只放图片和常见文档，大小有硬上限——文件是
 * base64 过 JavascriptInterface 桥再在页面里 atob 还原的，桥和页面
 * 内存都不是无底洞，上限当场明说，不让它发到一半才死。
 */
object FilePolicy {
    const val MAX_BYTES = 8L * 1024 * 1024
    const val MAX_IMAGE_RECOMPRESS_BYTES = 32L * 1024 * 1024  // 再大的图解码本身就危险

    val DOC_MIMES = setOf(
        "application/pdf", "text/plain", "text/markdown", "text/csv",
        "application/json", "application/zip",
        "application/msword",
        "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        "application/vnd.ms-excel",
        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
        "application/vnd.ms-powerpoint",
        "application/vnd.openxmlformats-officedocument.presentationml.presentation",
        "application/rtf", "text/rtf")

    const val MAX_VIDEO_BYTES = 128L * 1024 * 1024 // chunked bridge streaming, auto, no user compression  // 视频过桥上限，明说不装

    /** 选择器 MIME 表。上游 v40：以前只有图片通配+文档，图库里视频
     *  根本不显示（真机反馈）。图片/视频/音频通配 + 文档逐个列。 */
    fun pickerTypes(): Array<String> =
        (listOf("image/*", "video/*", "audio/*") + DOC_MIMES).toTypedArray()

    fun isImage(mime: String): Boolean = mime.startsWith("image/")
    fun isVideo(mime: String): Boolean = mime.startsWith("video/")
    fun allowed(mime: String): Boolean =
        isImage(mime) || isVideo(mime) || mime.startsWith("audio/") || mime in DOC_MIMES

    /** null = 放行；不然是当场说给用户听的那句话。 */
    fun rejectReason(name: String, mime: String, bytes: Long): String? {
        if (!allowed(mime))
            return "「$name」这种文件（$mime）我先不发。现在放行图片、视频、音频和常见文档" +
                "（PDF、Word、Excel、PPT、文本、zip），别的等你定了再开。"
        if (bytes <= 0) return "「$name」读出来是空的，我没发。"
        val cap = if (isVideo(mime)) MAX_VIDEO_BYTES else MAX_BYTES
        if (bytes > cap && !(isImage(mime) && bytes <= MAX_IMAGE_RECOMPRESS_BYTES))
            return "「$name」有 " + humanBytes(bytes) + "，超过我定的 " +
                humanBytes(cap) + " 上限（文件要过页面那座桥，再大容易发到一半死掉）。" +
                "你压小一点，或者换个文件。"
        return null
    }

    fun humanBytes(n: Long): String = when {
        n < 1024 -> n.toString() + " B"
        n < 1024 * 1024 -> (n / 1024).toString() + " KB"
        else -> String.format("%.1f MB", n / 1024.0 / 1024.0)
    }

    /**
     * 塞进页面时用的唯一名字。旧版每条消息的图都叫 museisland-window.jpg，
     * 输入区躺着残留也分不清是哪条的——唯一名字是附件认领的地基。
     * 原名保留在后面，官网里看着还是用户选的那个文件。
     */
    fun wireName(id: String, original: String): String {
        val clean = original.replace(Regex("[\\\\/:*?\"<>|]"), "_")
            .trim().take(80).ifEmpty { "file" }
        return "museisland-$id-$clean"
    }
}
