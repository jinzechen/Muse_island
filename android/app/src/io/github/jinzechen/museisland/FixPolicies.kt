package io.github.jinzechen.museisland

/**
 * 通用修复策略的纯判定（与上游私人版同规矩，执行在 ShellService /
 * WebCapsule）：助理角色三键对账、通话音频保护、判死闩。
 * 这里只判形态和时机，不碰系统设置、不碰录音，离机桩测在
 * android/tests/FixPoliciesTest.kt。
 */

/**
 * 助理角色对账。系统/厂商会把默认助理键冲走或抢回：assistant 与
 * voice_interaction_service 两键之外，voice_recognition_service
 * 非空指别家也算分叉（空不算，系统可由 voice 服务 xml 推导，
 * 硬写只会触发无谓打架）。只写分叉的键；刚写回一分钟内又分叉
 * 说明有人明确拒绝，停手十分钟不打架；用户亲手在设置页整齐
 * 改指别家，让行 24 小时不抢。
 *
 * 公开版默认不启用：使用者没把本应用选成默认助理之前，执行层
 * 根本不进对账（见 ShellService.reclaimAssistant 的启用闸），
 * 这里的判定只在启用后才被问到。
 */
object AssistantReclaim {
    const val ME =
        "io.github.jinzechen.museisland/io.github.jinzechen.museisland.IslandVoiceInteractionService"
    private const val ME_SHORT =
        "io.github.jinzechen.museisland/.IslandVoiceInteractionService"
    const val ME_RECOGNITION =
        "io.github.jinzechen.museisland/io.github.jinzechen.museisland.IslandRecognitionService"
    private const val ME_RECOGNITION_SHORT =
        "io.github.jinzechen.museisland/.IslandRecognitionService"
    private const val MY_PKG = "io.github.jinzechen.museisland"
    const val KEY_ASSISTANT = "assistant"
    const val KEY_VOICE = "voice_interaction_service"
    const val KEY_RECOGNITION = "voice_recognition_service"
    const val FIGHT_WINDOW_MS = 60_000L
    const val HOLD_OFF_MS = 10 * 60_000L
    /** 梯度对账：助理键变化/解锁/守护起来后四档复查，旧梯度整组作废。 */
    val RECONCILE_DELAYS_MS = longArrayOf(1_000L, 5_000L, 15_000L, 30_000L)
    /** 亲手改让行时长：设置页前台整齐改指别家，24 小时不抢。 */
    const val MANUAL_YIELD_MS = 24 * 60 * 60_000L

    enum class Action { NONE, WRITE, WAIT, HOLD_OFF, NO_WRITE, YIELD_MANUAL }

    /** [diverged] 哪几个 key 不指本应用；[reason] 是给日志的人话。 */
    data class Plan(val action: Action, val diverged: List<String>, val reason: String)

    fun isMine(value: String?): Boolean = value == ME || value == ME_SHORT

    fun isMineRecognition(value: String?): Boolean =
        value == ME_RECOGNITION || value == ME_RECOGNITION_SHORT

    /** 组件串的包名部分；空/格式不对返回空。 */
    fun pkgOf(value: String?): String =
        value?.substringBefore('/')?.trim().orEmpty()

    /**
     * 亲手改的判定：assistant 与 voice 两键整齐地一起改指同一
     * 别家包——这是系统设置页切换助理的形态；单键漂移、改空、
     * 两键指两家，都是系统冲/厂商抢的形态，不让行。调用方还要
     * 叠加「设置页在前台」证据才算亲手改，这里只判形态。
     */
    fun coherentOtherSwitch(assistant: String?, voice: String?): String? {
        if (isMine(assistant) || isMine(voice)) return null
        val pa = pkgOf(assistant); val pv = pkgOf(voice)
        if (pa.isEmpty() || pv.isEmpty() || pa != pv) return null
        if (pa == MY_PKG) return null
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
        // 识别键空值不算分叉：系统可由 voice 服务 xml 推导，
        // 可能常态为空，硬写只会触发无谓打架；非空指别家才算。
        if (!recognition.isNullOrBlank() && !isMineRecognition(recognition))
            diverged.add(KEY_RECOGNITION)
        if (diverged.isEmpty()) return Plan(Action.NONE, diverged, "助理设置都指本应用")
        // 亲手改让行：已在让行期内不抢；新发现整齐改指别家且设置页
        // 在前台，判亲手改开始让行。后台被抢没有设置页证据，照写回。
        if (now < manualYieldUntil) return Plan(Action.YIELD_MANUAL, diverged,
            "助理已被亲手改指别家，让行期内不抢（想换回本应用在设置里选回，或等让行到期）")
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
            "助理设置分叉：" + diverged.joinToString(",") + " 不指本应用，只写回分叉的键")
    }

    /** 写后回读：写过的键都得指本应用；读失败或对不上，都算系统没认。 */
    fun verify(assistant: String?, voice: String?, readFailed: Boolean = false,
               recognition: String? = null, wroteRecognition: Boolean = false): Boolean =
        !readFailed && isMine(assistant) && isMine(voice) &&
            (!wroteRecognition || isMineRecognition(recognition))
}

/**
 * 通话音频保护状态机：进通话停守护录音让麦（卸载），通话结束
 * 延迟 1.2 秒恢复（重载），闸门没过 2.5/5 秒退避重试，代次作废
 * 过期恢复。纯判定在这里，执行在 ShellService。公开版持续录音
 * 默认关，执行层只在使用者亲手开过录音时才走恢复，判定里的
 * userPaused 由执行层把「没开录音」一并算进去。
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

/**
 * 判死闩。DOM inCall 只认挂断钮可见，是弱信号：页面 UI 陈旧时
 * pc 全 closed、麦轨全没，挂断钮还在，轮询照样报 inCall=true。
 * 心跳硬证据判死清掉本地状态后不留闩，下一轮弱信号又把状态
 * 顶回去，几秒一轮自激翻面。判死上闩后陈旧弱信号不再采信；
 * 解除三条路：DOM inCall 变 false（页面真回可拨，调用方解闩）、
 * 心跳出现真连接、用户亲手再拨（调用方解闩）。拨号进行中不
 * 抑制，自动重拨的接通信号照常采信。
 */
object DeadCallLatch {
    fun suppress(latchAt: Long, domInCall: Boolean, pcStates: List<String>,
                 micTracks: List<String>, dialing: Boolean): Boolean {
        if (latchAt <= 0L || !domInCall || dialing) return false
        val pcs = pcStates.filter { it.isNotEmpty() && it != "new" }
        if (pcs.any { it == "connected" }) return false
        if (pcs.isEmpty() && micTracks.any { it == "live" }) return false
        return true
    }

    /**
     * 上闩的硬证据（心跳判死）：挂断钮还在，但 pc 全关/全失败，
     * 或麦轨全没且连接不在。软证据（电平包龄之类）不判死，
     * 一通真电话不许被安静掐掉。调用方连续两轮硬证据才上闩。
     */
    fun hardDead(domInCall: Boolean, pcStates: List<String>,
                 micTracks: List<String>): Boolean {
        if (!domInCall) return false
        val pcs = pcStates.filter { it.isNotEmpty() && it != "new" }
        if (pcs.isNotEmpty() && pcs.all { it == "closed" || it == "failed" })
            return true
        val pcConnected = pcs.any { it == "connected" }
        return micTracks.isNotEmpty() && micTracks.all { it == "ended" } && !pcConnected
    }

    const val HARD_ROUNDS = 2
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
