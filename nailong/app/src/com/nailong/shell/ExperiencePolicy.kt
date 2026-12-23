package com.nailong.shell

import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.pow

/**
 * 收官段的纯逻辑（2026-12-21 用户 18:11–18:15 定的五道题）：电平曲线、
 * 口型门、岛触摸分区、屏幕文字整理。这个文件故意不碰 Android，桩测能
 * 直接编译这份源码真跑（实施记录/04-校验脚本），和 Surface.kt 一个规矩。
 *
 * 电平这条先说清缺口：探针量不到这台手机正常说话的原始 RMS 分布
 * （实施记录/00 第 3 节，旧版只进 logcat 早滚没了），第 1 段已经把
 * 30 秒分位数落盘，所以这里的参数是按 03 逆向第 8 节的量级
 * （正常说话麦 RMS 约 0.01–0.03、包络样本反推中位约 0.022）定的，
 * 故意偏灵敏。下一通真机通话的「RMS 30秒分布」一行出来，要调也只调
 * 这里的几个数。
 */

/**
 * 自适应噪声底 + dB 对数映射（03 第 8 节三处一起改的第一处）。
 *
 * 旧版三个锚点全是写死的绝对 RMS，换个环境、离手机远一点整条曲线就
 * 偏了，正常说话压在 0.3 上下。现在底跟着环境走：样本比底低，底
 * 较快跟下去；样本在底附近，底慢慢爬上去；样本明显是人声，底一动
 * 不动——说话本身不许把门槛抬高，那是越说越看不见。底以上按 dB
 * 对数走，和能量条 dbToLevel 一个思路，两边一套语言。
 *
 * [minGate] 是门槛的地板：远端安静时 RMS 是真零，底会贴到下限，
 * 没有地板的话一点网络噪声就满屏光。门槛 = max(minGate, 底×1.6)。
 */
class AdaptiveLevel(
    private val minGate: Float,
    private val rangeDb: Float,
    initialFloor: Float = 0.003f
) {
    @Volatile var floor: Float = initialFloor; private set

    /** 每包喂一次原始 RMS（桥是 33ms 一包，下面的步长按这个节奏算）。 */
    fun feed(rms: Float) {
        val r = rms.coerceIn(0f, 1f)
        floor = when {
            r < floor -> floor + (r - floor) * 0.15f          // 安静了，底跟下去
            r < floor * 4f -> floor + (r - floor) * 0.008f   // 底附近慢慢爬：吵环境底噪 0.008 也跟得上，正常人声是底的八倍开外，进不了这条
            else -> floor                                       // 人声，不许抬门槛
        }.coerceIn(0.0006f, 0.02f)
    }

    fun gate(): Float = maxOf(minGate, floor * 1.6f)

    /** RMS → 0..1。门槛以下归零，门槛以上 rangeDb 到满，0.75 次幂把中段抬起来。 */
    fun level(rms: Float): Float {
        val g = gate()
        if (rms <= g) return 0f
        val db = 20f * log10(rms / g)
        return (db / rangeDb).coerceIn(0f, 1f).toDouble().pow(0.75).toFloat()
    }

    companion object {
        // 麦：正常说话 0.01–0.03 要落在看得见的中段，喊声只是更亮更宽。
        // 底 0.003 时门槛 0.0048，0.02 → 约 0.47，0.03 → 约 0.57，0.1 → 约 0.83
        fun mic() = AdaptiveLevel(minGate = 0.0045f, rangeDb = 34f)
        // 远端是播放链的数，天然比麦大；安静是真零，地板防网络噪声满屏
        fun remote() = AdaptiveLevel(minGate = 0.006f, rangeDb = 30f, initialFloor = 0.002f)
    }
}

/**
 * 光圈几何（03 第 8 节第二、三处）：伸展由 level 一家说了算，频段只
 * 调起伏，基线和说话态拉开。
 *
 * 旧版 `6 + 30*level*(0.32+0.88*band)` 把频段乘进总伸展，频段是字节
 * 频谱、人声段常常只有零点几，等于把 level 又打了对折。现在频段
 * 只是一个有界的加项：哪边鼓一点它管，整圈伸多远它管不着。AGSL 里
 * 抄的是这组数（EdgeGlowView 注释标了），改这里要两边一起改。
 */
object GlowMath {
    const val BASE_DP = 3f        // 安静基线：薄、暗、但还在（连着，在等你）
    const val SPAN_DP = 34f       // level 满时的伸展，level 一家说了算
    const val RIPPLE_DP = 7f      // 频段起伏的总幅度，有界
    const val BAND_MID = 0.35f    // 频段在这个值上下鼓/收

    fun extentDp(level: Float, band: Float): Float {
        val l = level.coerceIn(0f, 1f)
        val ripple = RIPPLE_DP * l * (band.coerceIn(0f, 1f) - BAND_MID)
        return (BASE_DP + SPAN_DP * l + ripple).coerceAtLeast(1.5f)
    }

    /** 亮度同理：level 主导，频段只小幅调。安静 0.16，正常说话就过半。 */
    fun brightness(level: Float, band: Float): Float {
        val l = level.coerceIn(0f, 1f)
        return (0.16f + 0.78f * l + 0.14f * l * (band.coerceIn(0f, 1f) - BAND_MID))
            .coerceIn(0f, 1f)
    }
}

/**
 * 口型门（第一档，02 第 3 块 + 03 第 11 节）：双阈值迟滞加保持判说话。
 *
 * 说话是连着的音节，RMS 在字和字之间会掉下去；单阈值会让形象在
 * 一句话中间抖着停。开口要过高阈值，停要跌破低阈值并持续
 * [HOLD_MS]——正常停顿两三百毫秒内停住，字间小坑不停。电平不新鲜
 * 或通话暂停，立刻判没在说：绝不回退假循环冒充同步。
 */
class LipSyncGate {
    companion object {
        const val ON_RMS = 0.010f     // 远端开口阈值（Phase 判说话用 0.008，这里略高防噪声）
        const val OFF_RMS = 0.005f    // 跌破这个才开始算停顿
        const val HOLD_MS = 260L      // 停顿保持：字间坑不停，真停两三百毫秒停
    }

    var speaking = false; private set
    private var belowSince = 0L

    /** [enabled]=false 是暂停听/没在通话这类硬停。[fresh] 是电平包还新鲜。 */
    fun update(now: Long, remoteRms: Float, fresh: Boolean, enabled: Boolean): Boolean {
        if (!fresh || !enabled) { speaking = false; belowSince = 0L; return false }
        if (!speaking) {
            if (remoteRms >= ON_RMS) { speaking = true; belowSince = 0L }
        } else if (remoteRms >= OFF_RMS) {
            belowSince = 0L
        } else if (belowSince == 0L) {
            belowSince = now
        } else if (now - belowSince >= HOLD_MS) {
            speaking = false; belowSince = 0L
        }
        return speaking
    }

    fun reset() { speaking = false; belowSince = 0L }
}

/**
 * call.mp4 的闭嘴点，数字来自探针逐帧实测（实施记录/00 第 4 节）：
 * 184 帧、25fps，整段只有第 48–79 帧张嘴（1.92–3.20 秒），其余全是
 * 闭着的微笑线。这素材本身没画说话的嘴，这一档能做到的是「出声才
 * 动、停顿停在闭嘴处」，嘴跟字走做不到，记录里明说了。
 */
object CallMouth {
    const val OPEN_START_MS = 1920    // 第 48 帧
    const val OPEN_END_MS = 3200      // 第 79 帧走完
    const val CLOSED_AFTER_MS = 3360  // 张嘴段之后第一个稳闭嘴点（第 84 帧）
    const val INITIAL_MS = 400        // 还没出声时停的闭嘴帧

    // 对视爆笑新素材的转头段（素材记录第 3 节，四个口型常量照用，
    // 张嘴段 f48–79 一毫秒没动）：f94 入缝 3760ms 起，含两道淡化帧和
    // f98–99 眨眼，到 f140=5600ms 已回原 call 正前。沉默落在这里时
    // 口型门让它看完这一眼再停，不冻在朝左或闭眼上；闭嘴跳帧跳到
    // 3360ms，离入缝还有 400ms，跳不过转头段，下次出声照样走过去
    const val GLANCE_START_MS = 3760
    const val GLANCE_END_MS = 5600
    fun inGlance(positionMs: Int): Boolean =
        positionMs in GLANCE_START_MS until GLANCE_END_MS

    /** 停的时候如果正张着嘴，返回该跳去的闭嘴点；已经闭着就原地停（null）。 */
    fun closedSeek(positionMs: Int): Int? =
        if (positionMs in OPEN_START_MS until OPEN_END_MS) CLOSED_AFTER_MS else null
}

/**
 * 岛触摸分区（用户定的 A 分区）：点奶龙本身放音效，左右两只都算；
 * 别处（中间、文字）是办事的。矩形用形象在屏幕上的真实位置，不按
 * 固定 dp 猜——任务面板展开时岛变宽、形象跟着挪，固定分区会错位。
 * 右槽没通话时是空的，传 null，点那里不装有一只奶龙。
 */
object IslandTouchPolicy {
    enum class Zone { DRAGON_LEFT, DRAGON_RIGHT, OTHER }

    /** 矩形是 [left, top, right, bottom] 屏幕像素。[slopPx] 给手指留一点余量。 */
    fun zone(x: Float, y: Float, left: IntArray?, right: IntArray?, slopPx: Int): Zone = when {
        inside(x, y, left, slopPx) -> Zone.DRAGON_LEFT
        inside(x, y, right, slopPx) -> Zone.DRAGON_RIGHT
        else -> Zone.OTHER
    }

    private fun inside(x: Float, y: Float, r: IntArray?, slop: Int): Boolean =
        r != null && r.size == 4 && r[2] > r[0] && r[3] > r[1] &&
            x >= r[0] - slop && x <= r[2] + slop && y >= r[1] - slop && y <= r[3] + slop
}

/** 三个音效随机：不连着重复同一个，连点才像随机，不然三下同声像坏了。 */
class SoundPicker(private val count: Int = 3) {
    // 避开最近两次(2026-12-21 真机:爆笑隔一次又来了一次,只记上一次
    // 拦不住 A-B-A)。三段素材下这意味着开头随机定序、之后轮着来,
    // 这是「最近两次不重复」的必然结果;素材多了随机性自己回来
    private val recent = ArrayList<Int>()
    fun next(random: (Int) -> Int): Int {
        if (count <= 1) return 0
        val banned = recent.takeLast(minOf(2, count - 1)).toSet()
        val pool = (0 until count).filter { it !in banned }
        val i = pool[random(pool.size).coerceIn(0, pool.size - 1)]
        recent.add(i); if (recent.size > 2) recent.removeAt(0)
        return i
    }
}

/**
 * 屏幕文字整理（提取当前屏幕文字，用户 18:1x 更正：点了才提取当下
 * 那一屏，录音一段都不碰）。可见性、自家排除、同帧对账在 TreeDiag
 * 和 CapturePolicy 那边已经做完了，这里只把节点整理成人读的顺序：
 * 按行（顶边差在容差内算同一行）从上到下、行内从左到右；同位置的
 * 重复文字（父子控件各报一遍）只留一条，不同位置的同字留着——
 * 聊天里两句「好的」是真两句。
 */
object ScreenTextPolicy {
    data class Line(val text: String, val left: Int, val top: Int, val right: Int, val bottom: Int)

    const val ROW_TOLERANCE_PX = 18
    const val DUP_NEAR_PX = 48

    fun clean(lines: List<Line>): List<String> {
        val kept = ArrayList<Line>()
        for (l in lines) {
            val t = l.text.trim().replace(Regex("[ \\t]+"), " ")
            if (t.isEmpty()) continue
            val c = l.copy(text = t)
            val dup = kept.any {
                it.text == t && abs(it.left - c.left) <= DUP_NEAR_PX &&
                    abs(it.top - c.top) <= DUP_NEAR_PX
            }
            if (!dup) kept.add(c)
        }
        // 行分组：先按顶边排，顶边跟本行第一条差在容差内就同行，行内按左边排
        val sorted = kept.sortedWith(compareBy({ it.top }, { it.left }))
        val rows = ArrayList<MutableList<Line>>()
        for (l in sorted) {
            val row = rows.lastOrNull()
            if (row != null && l.top - row.first().top <= ROW_TOLERANCE_PX) row.add(l)
            else rows.add(mutableListOf(l))
        }
        return rows.flatMap { r -> r.sortedBy { it.left }.map { it.text } }
    }

    /** 进对话流的正文。太长截断要明说截了多少条，不安静吞掉。 */
    fun body(texts: List<String>, capChars: Int = 4000): String {
        val sb = StringBuilder()
        var shown = 0
        for (t in texts) {
            if (sb.isNotEmpty() && sb.length + t.length + 1 > capChars) break
            if (sb.isNotEmpty()) sb.append('\n')
            sb.append(t); shown++
        }
        if (shown < texts.size)
            sb.append("\n…（还有 ").append(texts.size - shown).append(" 条没展示完，复制的是展示的这些）")
        return sb.toString()
    }
}
