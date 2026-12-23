package com.nailong.shell

/**
 * 对视爆笑的纯逻辑：实测朝向表 + 真对视判定 + 安静门/节制（2026-12-21）。
 *
 * 用户标准一句话：两个眼睛真的看在一起了才算。随机不许冒充对视，所以
 * 这里没有骰子、没有保底、没有「等太久就凑一次」——五板斧 01 学习报告的
 * 分工就是这么定的（随机最多管相位和节制，触发永远只认眼睛），而这版
 * 连相位都没动：左槽 5 秒、右槽 7.36 秒，口型门还让右槽只在出声和
 * 「看完这一眼」时走，两边什么时候撞上完全是播放位置自己的事。
 * 03 逆向那条「判定可以是假的」没采纳，那过不了用户这句标准；采纳的是
 * 它另两条：别为彩蛋养高频定时器（控制器只在通话且两槽在场时跑 60ms），
 * 熄屏/隐身时冻结而不是亮屏瞬间连环触发（这里直接不判、证据清零重攒）。
 *
 * 这个文件故意不碰 Android，桩测能直接编译这份源码真跑，和
 * ExperiencePolicy 一个规矩。播放位置、电平、熄屏这些真状态由
 * EyeContactLaugh 喂进来，判定只认喂进来的数。
 */

/** 岛上可能播的素材。跟 AvatarClip 一一对应，但不引用它，免得纯逻辑沾 Android。 */
enum class GazeClip { IDLE, WORK, THINK, CONNECT, CALL, CALL_GLANCE }

/** LEFT/RIGHT 指屏幕左右。FRONT 不算看着对方——正前是看着镜头外的人。 */
enum class GazeDir { LEFT, RIGHT, FRONT, HIDDEN }

data class GazeSeg(val startFrame: Int, val endFrameInclusive: Int,
                   val startMs: Int, val endMsExclusive: Int,
                   val dir: GazeDir, val clear: Boolean)

/** 一个槽在这一拍的真状态：播放器真在播哪条、播到哪、是不是真在动。 */
data class GazeSample(val clip: GazeClip?, val positionMs: Int, val playing: Boolean)

/**
 * 眼睛朝向实测表（2026-12-21 逐帧量瞳孔共模+脸 yaw，G=两者之和，
 * |G|≥0.28 且放大图能确认才算 clear；见 对视爆笑/眼睛朝向实测.md）。
 * 右槽 call 是新素材的成片表（镜像 idle 转头段拼进原 call，编码后逐帧
 * 重测，见 对视爆笑/素材/右槽朝左素材-记录.md 和成片朝向表-B.json）：
 * 原 call 184 帧全程正前，真对视概率是 0，所以才换的素材，不是调参。
 * 边界不确定度约 ±2 帧；weak 是转头过渡或微偏，48dp 下多半读作正前，
 * 判对视只用 clear。
 */
object EyeGazeTable {
    // idle: 120 帧 / 24fps / 5000ms
    val IDLE: List<GazeSeg> = listOf(
        GazeSeg(0, 4, 0, 208, GazeDir.FRONT, false),
        GazeSeg(5, 6, 208, 292, GazeDir.HIDDEN, false),     // 眨眼核心
        GazeSeg(7, 35, 292, 1500, GazeDir.FRONT, false),
        GazeSeg(36, 38, 1500, 1625, GazeDir.RIGHT, false),  // weak 转头过渡
        GazeSeg(39, 60, 1625, 2542, GazeDir.RIGHT, true),   // clear 真转头朝屏幕右，峰值 G=+0.79
        GazeSeg(61, 63, 2542, 2667, GazeDir.RIGHT, false),  // weak 转回过渡
        GazeSeg(64, 119, 2667, 5000, GazeDir.FRONT, false),
    )
    // work: 120 帧 / 24fps / 5000ms。表留着作证据，判定不许用，理由见下
    val WORK: List<GazeSeg> = listOf(
        GazeSeg(0, 22, 0, 958, GazeDir.RIGHT, true),        // 3/4 侧脸朝右下看笔记本
        GazeSeg(23, 26, 958, 1125, GazeDir.HIDDEN, false),  // 眨眼
        GazeSeg(27, 89, 1125, 3750, GazeDir.RIGHT, true),
        GazeSeg(90, 93, 3750, 3917, GazeDir.HIDDEN, false), // 眨眼
        GazeSeg(94, 119, 3917, 5000, GazeDir.RIGHT, true),
    )
    // think: 120 帧 / 24fps / 5000ms
    val THINK: List<GazeSeg> = listOf(
        GazeSeg(0, 25, 0, 1083, GazeDir.FRONT, false),
        GazeSeg(26, 27, 1083, 1167, GazeDir.LEFT, false),
        GazeSeg(28, 45, 1167, 1917, GazeDir.LEFT, true),    // 明确朝左下看光球——方向反了，站左槽用不上
        GazeSeg(46, 46, 1917, 1958, GazeDir.LEFT, false),
        GazeSeg(47, 50, 1958, 2125, GazeDir.HIDDEN, false), // 眨眼
        GazeSeg(51, 54, 2125, 2292, GazeDir.FRONT, false),
        GazeSeg(55, 82, 2292, 3458, GazeDir.RIGHT, false),  // weak 微朝右，峰值 G=+0.25 没到门槛，48dp 下读作正前
        GazeSeg(83, 104, 3458, 4375, GazeDir.FRONT, false),
        GazeSeg(105, 107, 4375, 4500, GazeDir.HIDDEN, false),
        GazeSeg(108, 119, 4500, 5000, GazeDir.FRONT, false),
    )
    // connect: 120 帧 / 24fps / 5000ms，75% 时间举手仰头/闭眼，基本没眼睛
    val CONNECT: List<GazeSeg> = listOf(
        GazeSeg(0, 69, 0, 2917, GazeDir.HIDDEN, false),
        GazeSeg(70, 99, 2917, 4167, GazeDir.FRONT, false),  // 睁眼也只是正前
        GazeSeg(100, 119, 4167, 5000, GazeDir.HIDDEN, false),
    )
    // 官方 call: 全程正前（留作证据，判定不认它，右槽播的也不是它）
    val CALL: List<GazeSeg> = listOf(
        GazeSeg(0, 183, 0, 7360, GazeDir.FRONT, false),     // 只有歪头和平移，连眨眼都没有
    )
    // call-glance（新素材）: 184 帧 / 25fps / 7360ms，张嘴段 f48–79 一毫秒没动
    val CALL_GLANCE: List<GazeSeg> = listOf(
        GazeSeg(0, 97, 0, 3920, GazeDir.FRONT, false),      // 原 call 未动
        GazeSeg(98, 99, 3920, 4000, GazeDir.HIDDEN, false), // 真眨眼（原片 7.36 秒不眨）
        GazeSeg(100, 105, 4000, 4240, GazeDir.FRONT, false),
        GazeSeg(106, 108, 4240, 4360, GazeDir.LEFT, false), // weak 转头过渡
        GazeSeg(109, 130, 4360, 5240, GazeDir.LEFT, true),  // clear 明确朝屏幕左，峰值 G=−0.805
        GazeSeg(131, 134, 5240, 5400, GazeDir.LEFT, false), // weak 转回过渡
        GazeSeg(135, 183, 5400, 7360, GazeDir.FRONT, false),
    )

    fun durationMs(clip: GazeClip): Int = if (clip == GazeClip.CALL || clip == GazeClip.CALL_GLANCE) 7360 else 5000

    fun tableOf(clip: GazeClip): List<GazeSeg> = when (clip) {
        GazeClip.IDLE -> IDLE; GazeClip.WORK -> WORK; GazeClip.THINK -> THINK
        GazeClip.CONNECT -> CONNECT; GazeClip.CALL -> CALL; GazeClip.CALL_GLANCE -> CALL_GLANCE
    }

    /** 播放器循环位置归一到素材时长里，位置报得略超也查得到。 */
    fun normalized(clip: GazeClip, positionMs: Int): Int {
        val d = durationMs(clip)
        return ((positionMs % d) + d) % d
    }

    fun segAt(clip: GazeClip, positionMs: Int): GazeSeg? {
        val p = normalized(clip, positionMs)
        return tableOf(clip).firstOrNull { p >= it.startMs && p < it.endMsExclusive }
    }

    /**
     * 左槽这一刻算不算在看右边那只：只认 idle 的明确朝右段，且必须真在播。
     * 其余三条全部不算，逐条说清为什么，免得以后有人「优化」回来：
     * - work 表里是 clear 朝右（93%），但它朝右下看的是笔记本，眼睛比
     *   右槽低约 7dp 还朝下，视线从对方眼睛下方过去。算它的话右槽每次
     *   转头几乎必撞，爆笑廉价，而且画面是「一只干活、一只看它干活」，
     *   不是对视。
     * - think 朝右只有微偏（G 峰值 +0.25，没到 0.28），48dp 下读作正前；
     *   它唯一明确的段朝左，方向反了。
     * - connect 75% 时间没眼睛，睁眼那段是教科书正前。
     * 冻住的 clear 也不算：暂停在转头姿势上的奶龙不是在看谁，它只是停在那。
     */
    fun leftLookingAtPartner(s: GazeSample): Boolean =
        s.playing && s.clip == GazeClip.IDLE &&
            segAt(GazeClip.IDLE, s.positionMs).let { it != null && it.clear && it.dir == GazeDir.RIGHT }

    /** 右槽只认 CALL_GLANCE 的明确朝左段（4360–5240ms），同样必须真在播，
     *  「看完这一眼」期间在播就算，冻住的不算。官方 CALL 全程正前，
     *  万一右槽哪天播回它，这里也只会老老实实永不触发，不会误报。 */
    fun rightLookingAtPartner(s: GazeSample): Boolean =
        s.playing && s.clip == GazeClip.CALL_GLANCE &&
            segAt(GazeClip.CALL_GLANCE, s.positionMs).let { it != null && it.clear && it.dir == GazeDir.LEFT }
}

/** 一拍的全部输入。电平是真 RMS，[levelsFresh] 为假时宁可不笑。 */
data class EyeContactInput(
    val nowMs: Long,
    val enabled: Boolean,        // 设置开关，默认开
    val screenOn: Boolean,
    val islandHidden: Boolean,   // 岛隐身（笔圈/选文件那种整颗藏起来）
    val holdOn: Boolean,         // 暂停听
    val left: GazeSample,
    val right: GazeSample,
    val micRms: Float,
    val remoteRms: Float,
    val levelsFresh: Boolean,
    val micGate: Float,          // 麦的自适应门槛（AudioLevels.micGate()）
    val micMuted: Boolean = false,
)

enum class EyeContactSuppress {
    DISABLED,        // 开关关着
    TOO_EARLY,       // 接通头 20 秒，开场爆笑像开机动画
    COOLDOWN,        // 上次笑完还没过 75 秒
    MAX_REACHED,     // 这通已经笑满 3 次
    SPEAKING,        // 对上那一刻有人在说话，整段作废，不排队补笑
    STALE_LEVELS,    // 电平不新鲜，不知道安不安静，宁可不笑
    QUIET_TOO_SHORT, // 安静了但没安静够 400ms，眼睛先错开了
}

/** 一次裁决结果。笑了和「真对上但没笑」都往外报，日志靠它验收。 */
data class EyeContactEvent(
    val laugh: Boolean,
    val suppress: EyeContactSuppress?,  // laugh=true 时为 null
    val leftMs: Int,                     // 裁决那一刻左槽位置（素材内毫秒）
    val rightMs: Int,
    val contactMs: Long,                 // 双边 clear 已经连续多久
    val quietMs: Long,                   // 双边安静已经连续多久
    val laughCount: Int,                 // 这通电话到现在笑过几次（含这次）
)

/**
 * 判定状态机。一次「对视段」（双边 clear 从对上到错开）最多裁决一次：
 *
 * 1. 双边 clear 连续够 [CONTACT_MS] 才承认真对上，擦边 40ms 不算。
 *    采样断档超过 [MAX_SAMPLE_GAP_MS] 就重攒连续时间——中间没看见，
 *    不许假装一直对着。
 * 2. 真对上那一刻查节制和安静。有人说话/电平不新鲜/冷却里，整段
 *    当场作废并报一行，后面这段里再安静也不补笑——补的笑和对视脱钩，
 *    比没笑更假（01 报告原话）。唯一会等的情况是两边已经安静、只是
 *    还没安静够 [QUIET_MS]：那就在眼睛还对着的前提下等够，眼睛先
 *    错开就作废，这不叫排队，因果还连着。
 * 3. 熄屏/岛隐身/暂停听直接不判，证据清零；回来重新攒，亮屏瞬间
 *    不会因为「早对上了」立刻爆笑。
 *
 * 节制数字没有现成先例可抄（03 逆向查过，两家桌宠都没有彩蛋冷却），
 * 按定案走：接通头 20 秒不笑、冷却 75 秒、一通最多 3 次。自然拍频
 * 模拟是平均 20 秒撞一次、78% 持续 200ms 以上，再扣掉安静门和这些
 * 节制，体感应该是「偶尔真撞上」，不是表演。真机日志出来再调也只调
 * 这里的几个数。
 */
class EyeContactPolicy {
    companion object {
        const val CONTACT_MS = 180L       // 双边 clear 最少连续这么久
        const val QUIET_MS = 400L         // 双边电平低于门槛最少持续这么久
        const val FIRST_QUIET_MS = 20_000L
        const val COOLDOWN_MS = 75_000L
        const val MAX_PER_CALL = 3
        const val MAX_SAMPLE_GAP_MS = 150L // 60ms 节拍，断档超这个就不敢说「连续」
        // 远端用口型门判停的同一个数（LipSyncGate.OFF_RMS=0.005），
        // 不另立阈值：口型门觉得奶龙停了，安静门才可能成立。麦不能写死
        // ——吵环境底噪 0.008 就永远不安静、彩蛋在吵地方直接死——所以麦
        // 认自适应噪声底的门槛（输入的 micGate，04 接口报告第 5 节）
        const val REMOTE_QUIET_RMS = 0.005f
    }

    private var callStartedAt: Long? = null
    private var lastLaughAt: Long? = null
    private var laughCount = 0
    private var lastTickAt: Long? = null
    private var contactSince: Long? = null
    private var quietSince: Long? = null
    private var episodeDone = false       // 这段对视已经裁决过（笑或作废）
    private var episodeEstablished = false // 这段已经够 180ms，在等安静够久
    private var episodeBlocked: EyeContactSuppress? = null // 这段里出过声/电平断过，整段作废
    private var frozenSince: Long? = null  // 熄屏/隐身/暂停从什么时候开始
    private var lastLeftMs = 0
    private var lastRightMs = 0
    private var lastContactMs = 0L
    private var lastQuietMs = 0L

    fun onCallStarted(nowMs: Long) {
        callStartedAt = nowMs
        lastLaughAt = null; laughCount = 0; frozenSince = null
        clearEvidence()
    }

    fun onCallEnded() {
        callStartedAt = null
        lastLaughAt = null; laughCount = 0; frozenSince = null
        clearEvidence()
    }

    private fun clearEvidence() {
        lastTickAt = null; contactSince = null; quietSince = null
        episodeDone = false; episodeEstablished = false; episodeBlocked = null
    }

    /**
     * 笑声真放出来了才记冷却和次数（04 第 4 节）。播放失败、或用户刚点
     * 的音效还在放被让路，都不白扣一通三次的额度；那一段对视照样算
     * 裁决过，不重试。
     */
    fun confirmLaugh(nowMs: Long) {
        laughCount++
        lastLaughAt = nowMs
    }

    /** 返回非空就是这一拍有裁决（笑，或真对上但被节制/说话拦下）。 */
    fun tick(i: EyeContactInput): EyeContactEvent? {
        val started = callStartedAt ?: return null   // 没通话一拍不判
        if (!i.screenOn || i.islandHidden || i.holdOn) {
            if (frozenSince == null) frozenSince = i.nowMs
            clearEvidence(); return null
        }
        // 冻结时钟（03 逆向的 Mascot 法）：熄屏/隐身/暂停超过 1 秒，
        // 接通时刻和上次笑时刻整体后移这段时间。亮屏瞬间不因为冷却
        // 「早到期了」连环触发，开场 20 秒也不会被熄屏睡过去
        frozenSince?.let { since ->
            val delta = i.nowMs - since
            if (delta > 1000L) {
                callStartedAt = callStartedAt?.plus(delta)
                lastLaughAt = lastLaughAt?.plus(delta)
            }
            frozenSince = null
        }

        val gapTooBig = lastTickAt?.let { i.nowMs - it > MAX_SAMPLE_GAP_MS || i.nowMs < it } ?: false
        lastTickAt = i.nowMs

        // 安静门：电平不新鲜当不安静。断档同样重攒，中间没听见不许算安静
        val quietNow = i.levelsFresh && i.remoteRms < REMOTE_QUIET_RMS &&
            (i.micMuted || i.micRms <= i.micGate)
        if (!quietNow) quietSince = null
        else if (quietSince == null || gapTooBig) quietSince = i.nowMs

        val contact = EyeGazeTable.leftLookingAtPartner(i.left) &&
            EyeGazeTable.rightLookingAtPartner(i.right)
        if (!contact) {
            // 已经真对上、在等安静够久，眼睛先错开了：这段作废，记一行
            val pending = if (episodeEstablished && !episodeDone)
                EyeContactEvent(false, EyeContactSuppress.QUIET_TOO_SHORT,
                    lastLeftMs, lastRightMs, lastContactMs, lastQuietMs, laughCount)
                else null
            contactSince = null; episodeDone = false; episodeEstablished = false; episodeBlocked = null
            return pending
        }

        if (contactSince == null) {
            contactSince = i.nowMs; episodeDone = false
            episodeEstablished = false; episodeBlocked = null
        } else if (gapTooBig && !episodeDone) {
            // 断档前对了多久不作数，连续时间重攒；已裁决的段保持已裁决，
            // 免得主线程卡一下就把同一段再裁决一遍
            contactSince = i.nowMs; episodeEstablished = false; episodeBlocked = null
        }
        // 这段对视里只要出过声（或电平断过），整段作废：说话时对上的
        // 直接放弃，不排队补笑。话停在对上之前、只是安静没攒够 400ms
        // 的不算出声，那个在下面等够就行，因果还连着
        if (!quietNow && episodeBlocked == null)
            episodeBlocked = if (!i.levelsFresh) EyeContactSuppress.STALE_LEVELS
                else EyeContactSuppress.SPEAKING
        if (episodeDone) return null

        val contactMs = i.nowMs - contactSince!!
        val quietMs = quietSince?.let { i.nowMs - it } ?: 0L
        lastLeftMs = EyeGazeTable.normalized(GazeClip.IDLE, i.left.positionMs)
        lastRightMs = EyeGazeTable.normalized(GazeClip.CALL_GLANCE, i.right.positionMs)
        lastContactMs = contactMs; lastQuietMs = quietMs
        if (contactMs < CONTACT_MS) return null
        episodeEstablished = true

        fun suppressed(why: EyeContactSuppress): EyeContactEvent {
            episodeDone = true
            return EyeContactEvent(false, why, lastLeftMs, lastRightMs,
                contactMs, quietMs, laughCount)
        }
        if (!i.enabled) return suppressed(EyeContactSuppress.DISABLED)
        if (i.nowMs - started < FIRST_QUIET_MS) return suppressed(EyeContactSuppress.TOO_EARLY)
        if (laughCount >= MAX_PER_CALL) return suppressed(EyeContactSuppress.MAX_REACHED)
        if (lastLaughAt?.let { i.nowMs - it < COOLDOWN_MS } == true)
            return suppressed(EyeContactSuppress.COOLDOWN)
        episodeBlocked?.let { return suppressed(it) }
        if (quietMs < QUIET_MS) return null   // 眼睛还对着，等安静够久；错开就在上面作废

        episodeDone = true
        // 次数先按「这次算上」报给日志，真记账等 confirmLaugh
        return EyeContactEvent(true, null, lastLeftMs, lastRightMs,
            contactMs, quietMs, laughCount + 1)
    }
}
