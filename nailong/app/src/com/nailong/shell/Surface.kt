package com.nailong.shell

/**
 * 单状态机（2026-12-21 0.5.0 第 2 段）。
 *
 * 用户那句「单独，只存在一个生命周期」翻译成代码就是这一个变量：
 * 现在谁在场只有一个主人。以前没有——会话、岛、网页、Activity 四个
 * 系统各记各的布尔值，每个入口函数自己记着要藏谁，漏记一个就叠一层，
 * 日志就是全漏了，15:58 那张六层图是结构的默认输出，不是抽风。
 *
 * 规矩写死在这里，宿主（NailongSession）只提供每个状态的进出动作：
 * 1. 入口全走一扇门 [SurfaceMachine.go]。先关旧状态的界面，再开新的，
 *    顺序不许任何调用方自己排。
 * 2. 同状态重复进直接忽略（连点日志五次只有一个实例，第一道闸就是它）。
 * 3. 转移途中再来的请求排队，当前转移走完再处理，不许嵌套到一半
 *    又拆另一半。
 * 4. 进新状态失败（圈选容器没建好、日志页拉不起来）就干净退回原状态，
 *    不许停在「状态说在日志、画面什么都没有」。
 *
 * 这个文件故意不碰 Android：状态转移、边缘手势判定、岛状态过期都是
 * 纯逻辑，桩测能直接编译这份源码真跑（实施记录/02-校验脚本）。
 * 通话不是界面状态。状态机只管界面在场，永远不碰 WebView 实例、
 * 音频轨道和拨号状态机；对网页只许挪位置、改可见性、改可聚焦性。
 */
enum class SurfaceState {
    ISLAND,   // 会话藏了，岛接管（通话照常跑，岛是它的样子）
    PANEL,    // 长按页：面板 + 坞 + 光，岛只留常态
    WEB,      // 岛和坞之间整块是网页，其余自有 UI 全退
    LOG,      // 日志页独占一屏，会话让开；离开关闭页面，文件不动
    CROP,     // 原屏 + 笔迹（圈选自己的三态保留，见 PenCropController）
    PICKER    // 系统文件选择器，奶龙整页隐身让路
}

/** App 侧普通导航不进状态机，但进出要报到，日志里才能对清当时谁在场。 */
enum class AppPage { NONE, HOME, TALK, LOG }

class SurfaceMachine(
    private val effects: Effects,
    private val log: (String) -> Unit = {},
    initial: SurfaceState = SurfaceState.ISLAND
) {
    interface Effects {
        /** 关掉 [state] 的界面（关界面不删内容）。[to] 是接下来要去哪。 */
        fun exit(state: SurfaceState, to: SurfaceState, why: String)
        /** 打开 [state] 的界面。返回 false = 没打开，状态机会退回 [from]。 */
        fun enter(state: SurfaceState, from: SurfaceState, why: String): Boolean
    }

    @Volatile var current: SurfaceState = initial; private set
    @Volatile var appPage: AppPage = AppPage.NONE; private set

    private class Req(val to: SurfaceState, val why: String, val reenter: Boolean)
    private val queue = ArrayDeque<Req>()
    private var transitioning = false

    /**
     * 唯一入口。[reenter] 只给系统生命周期用（会话被系统藏了又叫回来，
     * 状态可能还停在旧值，界面必须重摆一遍）；用户点击永远不带它，
     * 同状态连点就该被忽略。
     */
    fun go(to: SurfaceState, why: String, reenter: Boolean = false) {
        queue.addLast(Req(to, why, reenter))
        if (transitioning) return   // 途中来的排队，循环会接着处理
        transitioning = true
        try {
            var guard = 0
            while (queue.isNotEmpty()) {
                if (++guard > 32) {
                    // 正常序列到不了这：某处进出动作在互相触发。停在当前
                    // 状态并留痕，比无限循环把主线程拖死强
                    log("状态机队列转了 32 轮还没空，我停在 " + current + " 并丢掉剩下的请求")
                    queue.clear(); break
                }
                step(queue.removeFirst())
            }
        } finally { transitioning = false }
    }

    private fun step(r: Req) {
        val from = current
        if (r.to == from && !r.reenter) {
            log("已经在 " + from + "，重复进忽略 | why=" + r.why)
            return
        }
        // 先关旧的，再开新的。reenter 时旧的也要先关干净，不许在旧界面上再摆一层
        effects.exit(from, r.to, r.why)
        current = r.to
        if (effects.enter(r.to, from, r.why)) {
            log(from.toString() + " → " + r.to + " | why=" + r.why +
                (if (appPage != AppPage.NONE) " App页=" + appPage else ""))
            return
        }
        log("进 " + r.to + " 失败（why=" + r.why + "），干净退回 " + from)
        effects.exit(r.to, from, "进" + r.to + "失败收尾")
        current = from
        if (!effects.enter(from, r.to, "进" + r.to + "失败退回")) {
            // 原状态也回不去（会话已经没了之类）：岛是永远接得住的那个
            log("退回 " + from + " 也失败，落岛上（岛窗可能不在，这是降级状态，自检会补）")
            effects.exit(from, SurfaceState.ISLAND, "兜底落岛")
            current = SurfaceState.ISLAND
            effects.enter(SurfaceState.ISLAND, from, "兜底落岛")
        }
    }

    fun reportAppPage(page: AppPage, present: Boolean) {
        val next = if (present) page
            else if (appPage == page) AppPage.NONE else appPage
        if (next == appPage) return
        appPage = next
        log("App 页报到：" + page + (if (present) " 进来" else " 离开") +
            " | 界面状态=" + current)
    }
}

/**
 * 全局那一台。会话实例会被系统回收重建，状态不能跟着实例死，所以
 * 机器住这里，会话出生时把自己绑成宿主。没宿主时进出动作当成功记账
 * （进程刚起、会话还没建过），宿主一绑上就按当前状态对齐。
 */
object Surface {
    @Volatile var host: SurfaceMachine.Effects? = null
    @Volatile var logSink: (String) -> Unit = {}

    val machine = SurfaceMachine(object : SurfaceMachine.Effects {
        override fun exit(state: SurfaceState, to: SurfaceState, why: String) {
            host?.exit(state, to, why)
        }
        override fun enter(state: SurfaceState, from: SurfaceState, why: String): Boolean =
            host?.enter(state, from, why) ?: true
    }, log = { logSink(it) })

    val current: SurfaceState get() = machine.current
    fun go(to: SurfaceState, why: String, reenter: Boolean = false) =
        machine.go(to, why, reenter)
}

/**
 * 日志页单实例守卫的逻辑层。状态机的同状态忽略是第一道闸，清单的
 * singleTop 加 CLEAR_TOP 是系统层那道，这道记「页面现在开着没有」：
 * 连点、恢复时序撞车、Activity 还没 onCreate 又来一次，都只认第一次。
 */
class SinglePageGuard {
    @Volatile var open = false; private set
    /** true = 这次该真开；false = 已经开着（或正在开），调用方什么都别做。 */
    @Synchronized fun tryOpen(): Boolean {
        if (open) return false
        open = true; return true
    }
    @Synchronized fun closed() { open = false }
}

/**
 * 边缘手势（网页态的返回，六问题修复重定数）。
 *
 * 旧数留 24dp 给 HyperOS、认 24~56dp 起手，真机探针推翻了它：用户
 * 起手在离边 2~11dp，DOWN 到了奶龙手里，整条带在他手指右边；而带
 * 里那 32dp 恰好是网页内容区，横向滚动从那儿起手会被抢走返回。
 * HyperGesture 反编译也是 0 位起、默认 20dp。现在带贴边 0~20dp，
 * 内容区整条还给网页。
 *
 * 判定三态，不跟官网横向滚动打架靠三件事叠：起手区先分家、方向早判
 * 纵向立刻放行整串、朝里 24dp 就接管不等 48dp。接管线不许再早，
 * 10dp 出头接管会把贴边的点按和轻扫都吞掉。
 *
 * 方向映射用户 2026-12-21 定了：按 HyperOS 原生逻辑，两边往里都是
 * 返回。收起成岛不抢返回这条手势。
 */
object EdgeGestures {
    // v29 时灵时不灵定因:带只有28dp正撞FSG抢夺,起手稍靠里(>28dp)落网页
    // 且bandOf判带外整串放行,斜一点又被1.5轴比/ay>ax早拒。判定带加宽到
    // 56dp(WebView监听覆盖29-56dp起手),门槛降到16dp赶在FSG抢走前成立,
    // 轴比放宽1.15,纵向明显占优才拒。
    const val EDGE_DP = 20f // s265:36dp吃发送键(离边25-31dp,真机日志x362-368),收窄到系统20dp          // 离边这么宽起手都算奶龙判定带
    const val SLOP_DP = 6f           // 位移过这个数开始判方向
    const val CLAIM_DP = 32f // v50:18dp只进跟手预览不锁方向,32dp才认领(官方黑色滑动按钮逻辑)
    const val AXIS_RATIO = 1.5f // v50 轴比收紧,正常滚动/斜滑不误退
    const val PREVIEW_DP = 18f     // 只跟手预览,不锁定方向
    const val PROBE_DP = 72f         // 探针日志只记离边这个范围内的起手

    enum class Swipe { LEFT_IN, RIGHT_IN, TOP_IN, BOTTOM_IN }
    enum class Action { BACK_TO_PANEL, COLLAPSE }
    enum class Verdict { PENDING, CLAIM, REJECT }

    var LEFT_IN: Action = Action.BACK_TO_PANEL
    var RIGHT_IN: Action = Action.BACK_TO_PANEL

    fun actionOf(s: Swipe): Action = if (s == Swipe.LEFT_IN) LEFT_IN else RIGHT_IN

    /** 起手在不在奶龙的带里。null = 不是奶龙的手势，触摸整串归网页。 */
    fun bandOf(startXDp: Float, widthDp: Float): Swipe? = when {
        startXDp >= 0f && startXDp <= EDGE_DP -> Swipe.LEFT_IN
        startXDp >= widthDp - EDGE_DP && startXDp <= widthDp -> Swipe.RIGHT_IN
        else -> null
    }

    /**
     * 三态判定。REJECT 之后调用方整串放行、连看都不看，网页纵向滚动
     * 和斜滑不受一点影响；旧写法整串盯着等 48dp，斜着滑远了也可能
     * 凑够横向分量误判。
     */
    fun judge(s: Swipe, dxDp: Float, dyDp: Float): Verdict {
        if (s == Swipe.TOP_IN || s == Swipe.BOTTOM_IN) {
            val inward = if (s == Swipe.TOP_IN) dyDp else -dyDp
            val ax = kotlin.math.abs(dxDp); val ay = kotlin.math.abs(dyDp)
            if (maxOf(ax, ay) < SLOP_DP) return Verdict.PENDING
            if (inward < 0f) return Verdict.REJECT
            if (ax > ay * 1.8f && ax > 20f) return Verdict.REJECT
            if (inward >= CLAIM_DP && ay >= AXIS_RATIO * ax) return Verdict.CLAIM
            if (inward >= 56f && ay >= 1.25f * ax) return Verdict.CLAIM
            return if (inward >= CLAIM_DP * 3) Verdict.REJECT else Verdict.PENDING
        }
        val inward = if (s == Swipe.LEFT_IN) dxDp else -dxDp
        val ax = kotlin.math.abs(dxDp); val ay = kotlin.math.abs(dyDp)
        if (maxOf(ax, ay) < SLOP_DP) return Verdict.PENDING
        if (inward < 0f) return Verdict.REJECT          // 朝外滑，不是返回
        if (ay > ax * 1.5f && ay > 20f) return Verdict.REJECT // v50 纵向占优就放行,不误退
        if (inward >= CLAIM_DP && ax >= AXIS_RATIO * ay) return Verdict.CLAIM
        if (inward >= 56f && ax >= 1.25f * ay) return Verdict.CLAIM // 滑够远第二档,防退不出
        return if (inward >= CLAIM_DP * 3) Verdict.REJECT else Verdict.PENDING
    }
}

/**
 * 岛上官网状态的过期规矩（探针定因：状态只进不出，70 分钟挂着一句
 * 旧活儿）。时间戳记的是「这个值第一次出现」的时刻——轮询每两秒把
 * 同一句旧话再读一遍不算新值，不然抱着一份死节点读到天荒地老也
 * 永远「新鲜」。超过 [STALE_MS] 没新值且不在通话，岛回常态，绝不
 * 继续挂旧状态。代价说清：一件活儿真干九十秒、状态词一个字没变，
 * 岛也会先回常态，等下一个新状态词来了再上岛——宁可少报，不报旧的。
 */
object OfficialStatusPolicy {
    const val STALE_MS = 90_000L
    const val EMPTY_CLEAR_MS = 10_000L    // 连续读不到状态这么久，清旧值
    const val BUSY_RESCAN_MS = 90_000L    // 忙碌词冻住这么久，清节点缓存重扫
    const val BUSY_RELOAD_MS = 4 * 60_000L // 重扫还不变、屏外空闲，才考虑重载
    const val RESTING = "奶龙"

    private val IDLE_WORDS = setOf("空闲中", "空闲", "待机", "待机中")

    fun isIdle(text: String): Boolean = text.trim() in IDLE_WORDS

    /** 岛现在该显示什么。[at] 是这个值第一次出现的时刻，0 = 没值。 */
    fun display(text: String, at: Long, now: Long, inCall: Boolean): String {
        if (text.isBlank()) return RESTING
        if (inCall) return text            // 通话中状态照官网，过期规矩不掺和
        if (isIdle(text)) return RESTING   // 任务结束就回常态，不挂着「空闲中」
        if (at <= 0 || now - at > STALE_MS) return RESTING
        return text
    }

    /** 左槽形象还能不能跟这个状态走。旧状态不残留，形象也一样回常态。 */
    fun isFresh(text: String, at: Long, now: Long, inCall: Boolean): Boolean =
        display(text, at, now, inCall) != RESTING || (inCall && text.isNotBlank())
}

/**
 * s68 预测返回（学 AOSP LauncherBackAnimationController：两段式——
 * 跟手段 progress 驱动位移/缩放/圆角，提交后第二段收尾；取消
 * 233ms 回弹。HyperOS 边缘返回同理：页面跟手指走、底下露出
 * 上一页、松手过线才真退）。旧写法 18dp 一到整页瞬间消失，
 * 跟手机系统动态特效不同步（用户 s68）。
 * HIG gestures.md › Best practices：即时反馈、帮人预测结果；
 * motion.md › Providing feedback：跟随手势、简短精确、可取消。
 */
object PredictiveBack {
    const val COMMIT_DP = 72f       // 松手朝里过这个数才真退
    const val FLING_DP_S = 700f     // 或甩速过这个数
    const val CANCEL_MS = 233L      // AOSP 取消回弹时长
    const val COMMIT_MS = 180L
    /** progress 0..1：朝里位移占屏宽三成算满（系统跟手不是 1:1 硬拖）。 */
    fun progress(inwardDp: Float, widthDp: Float): Float =
        (inwardDp / (widthDp * 0.30f)).coerceIn(0f, 1f)
    /** 跟手变换：位移阻尼 0.55、上限 110dp；缩放 1→0.90（官方 spec）；圆角 0→28dp。 */
    fun txDp(dir: Int, inwardDp: Float): Float =
        dir * (inwardDp * 0.55f).coerceAtMost(110f)
    fun scale(progress: Float): Float = 1f - 0.10f * progress // 官方 motion spec: Exit Scale 100%→90%
    fun radiusDp(progress: Float): Float = 28f * progress
    fun elevationDp(progress: Float): Float = 24f * progress
    fun commit(inwardDp: Float, velocityDpS: Float): Boolean =
        inwardDp >= COMMIT_DP || velocityDpS >= FLING_DP_S
}
