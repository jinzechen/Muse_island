package com.nailong.shell

/**
 * 六问题修复的纯逻辑层（2026-12-21 晚，五板斧 05 定数）。
 *
 * 六问共用一个病根：本地状态在撒谎。这里放的全是「拿实物证据做判定」
 * 的纯函数——无障碍名单合并、恢复冷却、头像选源和素材判定、通话判活、
 * 两段回执、滚底收敛、能量条状态。不碰 Android，桩测能编译这份源码
 * 真跑（五问题修复/实施校验）。调用方负责拿证据，这里负责不许证据
 * 不够时装确定。
 *
 * 思路出处说清：名单写回和冷却借 HyperGesture 的规矩（GPL-3.0，只借
 * 思路，代码自己写）；选源分层过滤借 twitch-no-downscale 的次序（01
 * 没读它的代码）；判活和对账借 Shizuku 的机制。没有一段是搬来的。
 */

/**
 * 无障碍名单的合并规矩。Maple 那条冲掉过一次，所以规矩写死在这。
 *
 * 2026-12-21 23:16 真机实锤补了硬闸：软重启后 App 读
 * enabled_accessibility_services 读到空（系统名单里奶龙和 Maple
 * 明明都在，root 也读得到），旧版 ensurePresent 把空当真名单，
 * 写了只有奶龙自己一条。系统这次没认那次写入，Maple 才没事；
 * 哪次写成了，Maple 就被冲掉。病根不在合并，在「读到的东西
 * 可不可信」没人验。
 *
 * 现在的规矩：读失败、读空、或名单里一个已知条目都没有，一律
 * 不写，accessibility_enabled 也不碰。已知条目是真实性证据——
 * 名单里至少得有奶龙或 Maple 的包名，才敢信这份原文是系统
 * 真名单，不是被 HyperOS 按 key 拦下来的假空。代价明说：名单
 * 真只剩别家（比如读屏）时进程内不修，那一层归 root 看门狗，
 * 它读得到原文，合并本来就安全。
 */
object AccessibilityList {
    const val ME = "com.nailong.shell/com.nailong.shell.NailongAccessibilityService"
    private const val ME_SHORT = "com.nailong.shell/.NailongAccessibilityService"

    /** 这台机上认得的包名。名单里一个都没有，就不信这份原文。 */
    private val KNOWN_PACKAGES = listOf("com.nailong.shell/", "dev.mapleai.code/")

    enum class Action { NO_WRITE, MERGE, ALREADY }

    /** [value] 只在 MERGE 时有；[reason] 是给日志的人话。 */
    data class Plan(val action: Action, val value: String?, val reason: String)

    /** 重绑两跳的值都从已验真的原文算，第二跳绝不靠复读。 */
    data class Rebind(val remove: String, val restore: String)

    private fun isMe(entry: String): Boolean {
        val e = entry.trim()
        return e == ME || e == ME_SHORT
    }

    private fun isKnown(entry: String): Boolean {
        val e = entry.trim()
        return KNOWN_PACKAGES.any { e.startsWith(it) }
    }

    fun containsMe(current: String?): Boolean =
        !current.isNullOrEmpty() && current.split(':').any { isMe(it) }

    /** 这份原文敢不敢信：读成了、非空、且至少含一个已知条目。 */
    fun trustworthy(current: String?, readFailed: Boolean = false): Boolean =
        !readFailed && !current.isNullOrBlank() && current.split(':').any { isKnown(it) }

    /** 合并结果必须含原文全部条目，连重复和认不出的都算，少一条都不许写。 */
    fun preservesAll(original: String, merged: String): Boolean {
        val rest = merged.split(':').toMutableList()
        for (p in original.split(':')) if (!rest.remove(p)) return false
        return true
    }

    /**
     * 决定写不写、写什么。奶龙已经在名单里（两种形态都算）就不写，
     * 哪怕是短形态或重复两条——顺手规整也是动别家的账，没必要。
     * 要合并时只在原文末尾追加自己，别家逐字节不动，顺序不动。
     */
    fun plan(current: String?, readFailed: Boolean = false): Plan {
        if (readFailed) return Plan(Action.NO_WRITE, null, "名单读失败了，读不到原文就不写")
        if (current.isNullOrBlank())
            return Plan(Action.NO_WRITE, null,
                "名单读到空。这多半是系统不给第三方应用读这个 key，不是名单真空了，我不写")
        if (!trustworthy(current))
            return Plan(Action.NO_WRITE, null,
                "名单里一个已知条目都没有，原文不可信，我不写，这层交给看门狗")
        if (containsMe(current)) return Plan(Action.ALREADY, null, "奶龙已经在名单里")
        val merged = current + ":" + ME
        if (!preservesAll(current, merged))
            return Plan(Action.NO_WRITE, null, "合并结果没保住原文全部条目，停手")
        return Plan(Action.MERGE, merged, "名单可信且没有奶龙，合并追加")
    }

    /**
     * 只给重绑那一跳用：原文验过真、奶龙在里面，才给两跳的值。
     * restore 就是原文一字不改。旧版第二跳复读一次再合并，复读
     * 到假空就会写成只有奶龙一条，那是跟 23:16 同一个坑。
     */
    fun rebind(current: String?, readFailed: Boolean = false): Rebind? {
        if (plan(current, readFailed).action != Action.ALREADY) return null
        val original = current!!
        return Rebind(withoutMe(original), original)
    }

    /** 写后回读必须跟写下去的一字不差；读失败或对不上都算系统没认。 */
    fun verify(written: String, readback: String?, readFailed: Boolean = false): Boolean =
        !readFailed && readback == written

    /** 摘掉自己，别家全程都在，Maple 不会闪断。只许喂验过真的原文。 */
    fun withoutMe(current: String?): String {
        if (current.isNullOrEmpty()) return ""
        return current.split(':').filter { !isMe(it) }.joinToString(":")
    }
}

/**
 * 恢复冷却。刚写回一分钟内又被摘，说明系统或用户在明确拒绝，认怂
 * 停手十分钟，不打架（HyperGesture 的 HOLD_OFF 思路）。重绑另有一条
 * 60 秒节流，系统真不给绑的时候不许每轮摘挂一遍。
 */
object RestoreGate {
    const val FIGHT_WINDOW_MS = 60_000L
    const val HOLD_OFF_MS = 10 * 60_000L
    const val REBIND_THROTTLE_MS = 60_000L

    enum class Verdict { RESTORE, HOLD_OFF, WAIT }

    /** [lastRestoreAt] 上次写回时刻，[holdUntil] 停手到什么时候。 */
    fun decide(now: Long, lastRestoreAt: Long, holdUntil: Long): Verdict = when {
        now < holdUntil -> Verdict.WAIT
        lastRestoreAt > 0 && now - lastRestoreAt < FIGHT_WINDOW_MS -> Verdict.HOLD_OFF
        else -> Verdict.RESTORE
    }

    fun rebindAllowed(now: Long, lastRebindAt: Long): Boolean =
        lastRebindAt <= 0 || now - lastRebindAt >= REBIND_THROTTLE_MS
}

/**
 * 默认助理两个设置的夺回规矩。
 *
 * 旧版每十秒只看 `assistant`：它还是奶龙就不动手，于是
 * `voice_interaction_service` 被软重启冲回小爱也没人补。长按认的
 * 是 LSPosed 钩子，所以长按照样叫得出奶龙；可语音交互服务绑着
 * 小爱时，奶龙的会话实例可能是空的，长按会走兜底 startCall，
 * 画面跟正规会话不一样。现在两个都看，任何一个不指奶龙，就把
 * 两个都写回奶龙，写完回读。
 *
 * 防打架照硬闸那套：读失败不写（证据不够别动手）；刚写回一分钟
 * 内又分叉，说明系统或别家在明确拒绝，停手十分钟；回读不一致
 * 同样停手十分钟。
 *
 * 一个边界明说：这套分不清「Maple 抢的」「系统冲的」和「用户亲手
 * 换回小爱」，用户在设置里换助理，十秒内会被写回奶龙，这就是
 * 跟他对着干。真正的出口是先停奶龙守护——守护停了服务就没了，
 * 这段代码根本不跑，想换谁换谁。日志里每次夺回都把写前的值记
 * 下来，用户要是被夺回了，查日志看得见是谁干的、什么时候。
 */
object AssistantReclaim {
    const val ME = "com.nailong.shell/com.nailong.shell.NailongVoiceInteractionService"
    private const val ME_SHORT = "com.nailong.shell/.NailongVoiceInteractionService"
    const val ME_RECOGNITION = "com.nailong.shell/com.nailong.shell.NailongRecognitionService"
    private const val ME_RECOGNITION_SHORT = "com.nailong.shell/.NailongRecognitionService"
    const val KEY_ASSISTANT = "assistant"
    const val KEY_VOICE = "voice_interaction_service"
    const val KEY_RECOGNITION = "voice_recognition_service"
    const val FIGHT_WINDOW_MS = 60_000L
    const val HOLD_OFF_MS = 10 * 60_000L
    /** s252 梯度对账（学 XGoogle 行为参数，AGPL 只学逻辑）：事件后四档复查。 */
    val RECONCILE_DELAYS_MS = longArrayOf(1_000L, 5_000L, 15_000L, 30_000L)
    /** 亲手改让行时长：设置页前台整齐改指别家，24 小时不抢（待用户确认）。 */
    const val MANUAL_YIELD_MS = 24 * 60 * 60_000L

    enum class Action { NONE, WRITE, WAIT, HOLD_OFF, NO_WRITE, YIELD_MANUAL }

    /** [diverged] 哪几个 key 不指奶龙；[reason] 是给日志的人话。 */
    data class Plan(val action: Action, val diverged: List<String>, val reason: String)

    fun isMine(value: String?): Boolean = value == ME || value == ME_SHORT

    fun isMineRecognition(value: String?): Boolean =
        value == ME_RECOGNITION || value == ME_RECOGNITION_SHORT

    /** 组件串的包名部分；空/格式不对返回空。 */
    fun pkgOf(value: String?): String =
        value?.substringBefore('/')?.trim().orEmpty()

    /**
     * 亲手改的判定（s252）：assistant 与 voice 两键整齐地一起改指
     * 同一别家包——这是系统设置页切换助理的形态；单键漂移、改空、
     * 两键指两家，都是系统冲/Maple 抢的形态，不让行。调用方还要
     * 叠加「设置页在前台」证据才算亲手改，这里只判形态。
     */
    fun coherentOtherSwitch(assistant: String?, voice: String?): String? {
        if (isMine(assistant) || isMine(voice)) return null
        val pa = pkgOf(assistant); val pv = pkgOf(voice)
        if (pa.isEmpty() || pv.isEmpty() || pa != pv) return null
        if (pa == "com.nailong.shell") return null
        return pa
    }

    fun plan(assistant: String?, voice: String?, readFailed: Boolean = false,
             now: Long = 0L, lastWriteAt: Long = 0L, holdUntil: Long = 0L,
             recognition: String? = null, manualYieldUntil: Long = 0L,
             settingsForeground: Boolean = false): Plan {
        if (readFailed) return Plan(Action.NO_WRITE, emptyList(),
            "助理设置读失败了，读不到原文就不写")
        val diverged = mutableListOf<String>()
        if (!isMine(assistant)) diverged.add(KEY_ASSISTANT)
        if (!isMine(voice)) diverged.add(KEY_VOICE)
        // 识别键空值不算分叉：系统可由 voice 服务 xml 推导，HyperOS
        // 可能常态为空，硬写只会触发无谓打架；非空指别家才算。
        if (!recognition.isNullOrBlank() && !isMineRecognition(recognition))
            diverged.add(KEY_RECOGNITION)
        if (diverged.isEmpty()) return Plan(Action.NONE, diverged, "助理设置都指奶龙")
        // 亲手改让行：已在让行期内不抢；新发现整齐改指别家且设置页
        // 在前台，判亲手改开始让行。后台被抢没有设置页证据，照写回。
        if (now < manualYieldUntil) return Plan(Action.YIELD_MANUAL, diverged,
            "助理已被亲手改指别家，让行期内不抢（想换回奶龙在设置里选回，或等让行到期）")
        val other = coherentOtherSwitch(assistant, voice)
        if (other != null && settingsForeground)
            return Plan(Action.YIELD_MANUAL, diverged,
                "两键整齐改指 " + other + " 且设置页在前台，判亲手改，让行 24 小时不抢")
        if (now < holdUntil) return Plan(Action.WAIT, diverged,
            "助理设置分叉了(" + diverged.joinToString(",") + ")，但还在停手期，不跟系统打架")
        if (lastWriteAt > 0 && now - lastWriteAt < FIGHT_WINDOW_MS)
            return Plan(Action.HOLD_OFF, diverged,
                "刚写回一分钟内助理设置又分叉(" + diverged.joinToString(",") +
                    ")，有人在明确拒绝，停手十分钟")
        return Plan(Action.WRITE, diverged,
            "助理设置分叉：" + diverged.joinToString(",") + " 不指奶龙，只写回分叉的键")
    }

    /** 写后回读：写过的键都得指奶龙；读失败或对不上，都算系统没认。 */
    fun verify(assistant: String?, voice: String?, readFailed: Boolean = false,
               recognition: String? = null, wroteRecognition: Boolean = false): Boolean =
        !readFailed && isMine(assistant) && isMine(voice) &&
            (!wroteRecognition || isMineRecognition(recognition))
}

/**
 * 通话音频保护状态机（s252，学 XGoogle SoundTriggerCallGuard 的
 * 卸载-延迟重载-退避逻辑，AGPL 只学逻辑干净重写）。奶龙没有 DSP
 * 模型可卸，等价物是守护录音：通话进停录音让麦（卸载），通话结束
 * 延迟 1.2 秒恢复（重载），闸门没过 2.5/5 秒退避重试，代次作废
 * 过期恢复。纯判定在这里，执行在 ShellService。
 */
object CallAudioGuard {
    const val RELOAD_DELAY_MS = 1_200L
    val RELOAD_RETRY_DELAYS_MS = longArrayOf(2_500L, 5_000L)

    enum class ReloadVerdict { RELOAD, RETRY, GIVE_UP }

    /** 第 [attempt] 次恢复（0=首档延迟后）：闸门全过才恢复。 */
    fun reloadVerdict(attempt: Int, inCall: Boolean, callIntent: Boolean,
                      userPaused: Boolean, hasPermission: Boolean,
                      imeUp: Boolean, otherRecording: Boolean): Pair<ReloadVerdict, String> {
        val blocked = when {
            inCall -> "还在通话中"
            callIntent -> "通话意图还在（拨号/重拨中）"
            userPaused -> "用户暂停了守护录音"
            !hasPermission -> "没录音权限"
            imeUp -> "输入法在场"
            otherRecording -> "别的 App 在录音"
            else -> null
        } ?: return ReloadVerdict.RELOAD to "闸门全过，恢复守护录音"
        // 用户暂停/没权限不是等一等能好的，不退避重试，状态 tick 兜底
        if (userPaused || !hasPermission)
            return ReloadVerdict.GIVE_UP to blocked + "，不退避重试，等状态变化"
        return if (attempt < RELOAD_RETRY_DELAYS_MS.size)
            ReloadVerdict.RETRY to blocked + "，" +
                RELOAD_RETRY_DELAYS_MS[attempt] / 1000.0 + " 秒后重试"
        else ReloadVerdict.GIVE_UP to blocked + "，退避用完，交给状态 tick 对账"
    }

    fun retryDelayMs(attempt: Int): Long =
        RELOAD_RETRY_DELAYS_MS[attempt.coerceIn(0, RELOAD_RETRY_DELAYS_MS.lastIndex)]
}

/** 页面头像候选的实物证据。JS 侧量全了再报，判定不在 JS 里散着写。 */
data class AvatarCandidate(
    val id: String,              // 源地址或 DOM 标识，迟滞认在任者靠它
    val isVideo: Boolean,
    val effOpacity: Double,      // 沿祖先连乘，display/visibility 不合格=0
    val paused: Boolean,
    val ended: Boolean,
    val readyState: Int,
    val geom: Double             // 几何距离，越小越像胶囊头像
)

/**
 * 选源分层过滤。先解节能抹平（JS 侧把胶囊头像排除出全暂停），这里
 * 才有资格说「暂停者不许赢」。交叉淡化期加迟滞防抖；全部出局返回
 * null，调用方保留上一条，不许回退站立——那正是 19:02 的病。
 */
object AvatarPick {
    const val OPACITY_FLOOR = 0.05
    const val GEOM_TIE = 0.1         // 透明度差小于这个数，几何才分胜负
    const val HYSTERESIS = 0.15      // 挑战者要赢在任者这么多才许换
    const val INCUMBENT_DROP = 0.5   // 在任者跌破这个数，不再保它

    fun eligible(c: AvatarCandidate): Boolean {
        if (c.effOpacity < OPACITY_FLOOR) return false
        if (c.isVideo && (c.paused || c.ended || c.readyState < 2)) return false
        return true
    }

    /** [incumbentId] 上一轮选中的。null = 这轮没合格的，保留上一条。 */
    fun pick(cands: List<AvatarCandidate>, incumbentId: String?): AvatarCandidate? {
        val ok = cands.filter { eligible(it) }
        if (ok.isEmpty()) return null
        // 视频在场时视频优先：img/canvas 是兜底，不跟真动画抢
        val pool = ok.filter { it.isVideo }.ifEmpty { ok }
        val best = pool.sortedWith { a, b ->
            val d = b.effOpacity - a.effOpacity
            when {
                kotlin.math.abs(d) >= GEOM_TIE -> if (d > 0) 1 else -1
                else -> a.geom.compareTo(b.geom)
            }
        }.first()
        val inc = pool.firstOrNull { it.id == incumbentId } ?: return best
        if (inc.id == best.id) return best
        // 迟滞：淡化中点附近不来回跳，岛上看着就是抽搐
        return if (best.effOpacity - inc.effOpacity > HYSTERESIS ||
            inc.effOpacity < INCUMBENT_DROP) best else inc
    }
}

/** 整份头像样本，带时刻和可信度。没选中就是 null，不带旧 sha。 */
data class AvatarSample(
    val sha: String,
    val shaState: String,        // ok / pending / failed / none
    val effOpacity: Double,
    val paused: Boolean,
    val ctMs: Int,
    val durMs: Int,
    val atMs: Long,
    val cands: String            // 候选明细一行，探针打架时带
)

data class ClipDecision(val clip: String, val phaseMs: Int, val reason: String)

/**
 * 素材判定收口，岛和面板大图共用（素材名用 AvatarClip 的名字，纯
 * 逻辑不依赖 Android 的枚举文件）。交叉校验双向：旧版只挡「词忙碌、
 * 页面站立」一个方向，反过来页面照赢，大图还没接校验，两个面能
 * 显示两个状态。规矩一条：透明度够高页面身份最可信、页面赢；透明度
 * 低说明正撞上过渡、按词走。
 */
object ClipResolve {
    const val TRUST_OPACITY = 0.9

    fun resolve(sample: AvatarSample?, pageClip: String?, wordClip: String?,
                fresh: Boolean, inCall: Boolean, previous: String?,
                now: Long): ClipDecision {
        if (!fresh && !inCall) return ClipDecision("IDLE", 0, "状态过期回常态")
        val word = wordClip ?: previous ?: "IDLE"
        if (sample == null) return ClipDecision(word, 0,
            if (wordClip != null) "没样本按词" else "没样本保留上一条")
        when (sample.shaState) {
            "pending" -> return ClipDecision(word, 0, "身份还没算出来按词")
            "failed" -> return ClipDecision(word, 0, "身份没算成按词")
            "none" -> return ClipDecision(word, 0, "选中不是视频按词")
        }
        if (pageClip == null) return ClipDecision(word, 0, "页面素材不认识按词")
        // 相位只在没暂停时算：冻结的 currentTime 冒充对齐比不对齐更坏
        val phase = if (sample.paused || sample.durMs <= 0) -1
            else ((sample.ctMs + (now - sample.atMs)) % sample.durMs).toInt()
        if (wordClip == null || pageClip == wordClip)
            return ClipDecision(pageClip, phase, "页面身份")
        return if (sample.effOpacity >= TRUST_OPACITY)
            ClipDecision(pageClip, phase, "打架但透明度够高认页面")
        else ClipDecision(wordClip, 0, "打架且在过渡按词")
    }
}

/** 通话心跳的实物证据。本地状态不在里面，它正是被审的那个。 */
data class CallEvidence(
    val hangVisible: Boolean,        // 挂断钮严格可见（透明度+祖先都过）
    val pcStates: List<String>,      // 每个 pc 的 connectionState
    val micTracks: List<String>,     // 每条麦轨 readyState
    val levelAgeMs: Long,            // 电平包多久没来了，-1=从没来过
    val micZeroMs: Long,             // 包在来但麦电平精确为零多久了
    val holdOn: Boolean,
    val micMuted: Boolean,
    val connectingGrace: Boolean = false  // 拨号/刚接通宽限：pc 还没建出来不判死
)

/**
 * 通话判活。硬证据才判死，软证据只判可疑并触发点亮复查——安静、
 * 静音、hidden 节流都长得像「没电平」，一通真电话不许被它掐掉。
 * 连续两轮硬证据才算数，计数在调用方，这里只判这一轮。
 */
object CallLiveness {
    enum class Verdict { LIVE, SUSPECT, DEAD, NOT_IN_CALL }

    const val LEVEL_STALE_MS = 5_000L
    const val MIC_ZERO_MS = 3_000L
    const val HARD_ROUNDS = 2

    fun judge(e: CallEvidence): Pair<Verdict, String> {
        if (!e.hangVisible) return Verdict.NOT_IN_CALL to "挂断钮严格不可见"
        val pcs = e.pcStates.filter { it.isNotEmpty() && it != "new" }
        if (pcs.isNotEmpty() && pcs.all { it == "closed" || it == "failed" })
            return Verdict.DEAD to "WebRTC 全关了(" + pcs.joinToString(",") + ")"
        val pcConnected = pcs.any { it == "connected" }
        if (e.micTracks.isNotEmpty() && e.micTracks.all { it == "ended" } && !pcConnected)
            return Verdict.DEAD to "麦轨全没了且连接不在"
        if (e.holdOn) return Verdict.LIVE to "用户暂停中，不判死"
        // s277 假通话：挂断钮在但 pc 空+麦轨空+无电平，不是没证据，
        // 是陈旧通话 UI 的硬死证据（装机重启恢复旧 DOM 实锤）。
        // 拨号/连接宽限、近期电平在则只判可疑，真通话/重连不误杀：
        // 重连时 pc 在 disconnected/connecting，不走空判这条。
        if (pcs.isEmpty() && e.micTracks.isEmpty() &&
            (e.levelAgeMs < 0 || e.levelAgeMs > LEVEL_STALE_MS)) {
            return if (e.connectingGrace)
                Verdict.SUSPECT to "空连接空麦轨无电平，连接宽限中先观察"
            else Verdict.DEAD to "挂断钮在但无pc无麦轨无电平，陈旧通话UI"
        }
        if (e.levelAgeMs > LEVEL_STALE_MS)
            return Verdict.SUSPECT to "电平包 " + e.levelAgeMs / 1000 + " 秒没来"
        if (!e.micMuted && e.micZeroMs > MIC_ZERO_MS &&
            e.micTracks.none { it == "live" })
            return Verdict.SUSPECT to "麦电平精确为零且没有活轨"
        return Verdict.LIVE to if (pcConnected) "连接在" else "挂断钮在且没硬死证据"
    }
}

/**
 * s255 判死闩。DOM inCall 只认挂断钮可见，是弱信号：页面 UI 陈旧时
 * pc 全 closed、麦轨全没，挂断钮还在，轮询照样报 inCall=true。
 * 心跳判死清掉本地状态后不留闩，下一轮弱信号又把状态顶回去，
 * 约 2.7 秒一轮自激翻面（2026-12-23 18:39–18:59 实测 437 次）。
 * 判死上闩后陈旧弱信号不再采信；解除三条路：DOM inCall 变 false
 * （页面真回可拨，调用方解闩）、心跳出现真连接、用户亲手再拨
 * （调用方解闩）。拨号进行中不抑制，自动重拨的接通信号照常采信。
 */
object DeadCallLatch {
    fun suppress(latchAt: Long, domInCall: Boolean, pcStates: List<String>,
                 micTracks: List<String>, dialing: Boolean): Boolean {
        if (latchAt <= 0L || !domInCall || dialing) return false
        val pcs = pcStates.filter { it.isNotEmpty() && it != "new" }
        // s277 真连接/重连中都解闩采信；空 pc+空麦轨的陈旧 DOM 继续抑制
        if (pcs.any { it == "connected" || it == "connecting" ||
                it == "checking" || it == "disconnected" }) return false
        if (pcs.isEmpty() && micTracks.any { it == "live" }) return false
        return true
    }
}

/**
 * 两段回执。DOM 里看见尾巴只是官网把乐观消息画出来了，网络请求
 * 成功之前它就画，会话死了照样画。翻「已送达」要第二段证据：
 * 点击之后有成功的非 GET 请求、或消息 id 变了、或页面活着且消息
 * 稳定存在过确认窗。慢几秒比假送达好。
 */
object AckPolicy {
    const val CONFIRM_WINDOW_MS = 3_000L

    enum class Verdict { PROVISIONAL, DELIVERED }

    fun judge(clickedAt: Long, firstSeenAt: Long, now: Long,
              netOkAt: Long, idChanged: Boolean, pageLive: Boolean): Pair<Verdict, String> {
        if (idChanged) return Verdict.DELIVERED to "消息 id 换成正式的了"
        if (netOkAt >= clickedAt && clickedAt > 0)
            return Verdict.DELIVERED to "点击之后官网请求成功了"
        if (pageLive && firstSeenAt > 0 && now - firstSeenAt >= CONFIRM_WINDOW_MS)
            return Verdict.DELIVERED to "页面活着且消息稳定存在过确认窗"
        return Verdict.PROVISIONAL to "页面画出来了，等官网确认"
    }
}

/** 滚底收敛认两个实数，不认溢出祖先的高度。 */
object ScrollConverge {
    fun done(scrollerFound: Boolean, remain: Int, lastBottomGap: Int): Boolean {
        if (!scrollerFound) return false
        return (remain in 0..8) || (lastBottomGap in -80..8)
    }
}

/**
 * 能量条状态。旧版包停 600ms 翻灰、来一包翻回流光，hidden 节流
 * 1Hz 时一亮一亮，用户读到的是「它在听」。没信号就稳定灰着：
 * 包稀、麦轨没了、双路精确为零过两秒，都算没信号，不加动画。
 */
object WavePolicy {
    enum class State { LIVE, MUTED, NO_SIGNAL }

    const val PACKET_STALE_MS = 600L
    const val ZERO_MS = 2_000L

    fun state(everSeen: Boolean, packetAgeMs: Long, zeroMs: Long,
              holdOn: Boolean, micDead: Boolean): State = when {
        !everSeen || packetAgeMs > PACKET_STALE_MS -> State.NO_SIGNAL
        micDead -> State.NO_SIGNAL
        holdOn -> State.MUTED
        zeroMs > ZERO_MS -> State.NO_SIGNAL
        else -> State.LIVE
    }
}

/**
 * s263 长按页底部流几何。输入胶囊进 content 纵向列后，高度实测、
 * 对话 weight 让位；这里只钉纯数：内容下边距（坞座/键盘贴边）与
 * 工具排+输入的堆高。旧写法按写死 52dp 预留，输入撑到 78dp 时
 * 差出的 26dp 压住 48dp 工具排，只剩弧边（2026-12-24 截图实证）。
 */
object PanelFlow {
    const val ACTION_ROW_H_DP = 48
    const val INPUT_GAP_DP = 6
    const val DOCK_SEAT_DP = 10 + 68   // DOCK_BOTTOM + DOCK_H
    const val GAP_DP = 10

    /** content 下边距：键盘态贴键盘 8dp；非键盘给通话坞留座+间隙。 */
    fun contentBottomMarginDp(keyboard: Boolean, sheetBottomGapDp: Int): Int =
        if (keyboard) 8 else DOCK_SEAT_DP - sheetBottomGapDp + GAP_DP

    /** 能量条+工具排+间隙+输入的堆高；键盘态前两排 GONE 不占。 */
    fun stackHeightDp(inputHeightDp: Int, keyboard: Boolean): Int =
        (if (keyboard) 0 else 36 + 2 + ACTION_ROW_H_DP + 4) +
            INPUT_GAP_DP + inputHeightDp

    /** 固定区+堆高+下边距装得进面板，对话区剩多少都行但不能为负。 */
    fun fits(panelHeightDp: Int, fixedAboveChatDp: Int,
             inputHeightDp: Int, keyboard: Boolean,
             sheetBottomGapDp: Int): Boolean =
        fixedAboveChatDp + stackHeightDp(inputHeightDp, keyboard) +
            contentBottomMarginDp(keyboard, sheetBottomGapDp) <= panelHeightDp
}

/**
 * s264 长按唤醒拨号判定。病根：onShow 先看本地 inCallNow，陈旧为真
 * 就设通话意图，心跳判死后僵尸重拨不查开关/意图来源——开关关着
 * 也能自动拨（2026-12-24 08:17 用户反馈）。规矩：长按只开页，拨号
 * 只认亲手点通话/重拨，或自动通话开关开着；陈旧在通话状态只许
 * 清状态，不许凭它重拨。
 */
object WakeCallPolicy {
    enum class Decision { RESUME, AUTO_DIAL, TEXT, TEXT_STALE }

    fun decide(inCallNow: Boolean, callIntentBefore: Boolean,
               autoCall: Boolean): Decision = when {
        // 真通话收起成岛再回页：意图是亲手/开关之前给的，恢复
        inCallNow && callIntentBefore -> Decision.RESUME
        // 本地说在通话却没人给过意图：陈旧状态，不设意图不拨
        inCallNow -> Decision.TEXT_STALE
        autoCall -> Decision.AUTO_DIAL
        else -> Decision.TEXT
    }

    /** 僵尸判死后能不能自动重拨：显式意图是硬闸，陈旧状态不算。 */
    fun canZombieRedial(showing: Boolean, explicitIntent: Boolean,
                        userEnded: Boolean, redials: Int): Boolean =
        showing && explicitIntent && !userEnded && redials < 2

    /** 自动来源拨号的纵深防御：开关关着一律拒绝，亲手来源不查开关。 */
    fun autoSourceAllowed(source: CallSource, autoCall: Boolean): Boolean =
        source == CallSource.MANUAL_REDIAL || autoCall
}

/** 拨号来源。亲手与自动分开，自动来源必须过开关闸。 */
enum class CallSource { MANUAL_REDIAL, AUTO_SWITCH, PROCESS_RESTORE }
