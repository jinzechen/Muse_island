package io.github.jinzechen.museisland

/** 助理对账/通话音频保护/判死闩纯判定桩测。跑法见 android/BUILDING.md */
private var checks = 0; private var failures = 0
private fun check(name: String, ok: Boolean, detail: String = "") {
    checks++; if (!ok) { failures++; println("FAIL $name $detail") }
}

fun main() {
    val me = AssistantReclaim.ME
    val other = "com.example.other/com.example.other.VoiceService"
    val otherRec = "com.example.other/com.example.other.RecognitionService"

    // 三键对账
    check("三键指自己不动作",
        AssistantReclaim.plan(me, me, recognition = AssistantReclaim.ME_RECOGNITION)
            .action == AssistantReclaim.Action.NONE)
    check("识别键空不算分叉",
        AssistantReclaim.plan(me, me, recognition = null)
            .action == AssistantReclaim.Action.NONE)
    check("识别键指别家只写识别键",
        AssistantReclaim.plan(me, me, recognition = otherRec).let {
            it.action == AssistantReclaim.Action.WRITE &&
                it.diverged == listOf(AssistantReclaim.KEY_RECOGNITION) })
    check("单键漂移写回该键",
        AssistantReclaim.plan(me, other, now = 100_000).let {
            it.action == AssistantReclaim.Action.WRITE &&
                it.diverged == listOf(AssistantReclaim.KEY_VOICE) })
    check("读失败不写",
        AssistantReclaim.plan(null, null, readFailed = true)
            .action == AssistantReclaim.Action.NO_WRITE)
    check("亲手改整齐+设置页前台让行",
        AssistantReclaim.plan(other, other, now = 100_000, settingsForeground = true)
            .action == AssistantReclaim.Action.YIELD_MANUAL)
    check("整齐改指别家但设置页不在前台照写回",
        AssistantReclaim.plan(other, other, now = 100_000, settingsForeground = false)
            .action == AssistantReclaim.Action.WRITE)
    check("让行期内不抢",
        AssistantReclaim.plan(other, me, now = 100_000, manualYieldUntil = 200_000)
            .action == AssistantReclaim.Action.YIELD_MANUAL)
    check("两键指两家不算亲手改",
        AssistantReclaim.coherentOtherSwitch(other,
            "com.example.two/com.example.two.VoiceService") == null)
    check("刚写回又分叉停手",
        AssistantReclaim.plan(me, other, now = 130_000, lastWriteAt = 100_000)
            .action == AssistantReclaim.Action.HOLD_OFF)
    check("停手期内等待",
        AssistantReclaim.plan(me, other, now = 100_000, holdUntil = 200_000)
            .action == AssistantReclaim.Action.WAIT)
    check("写后回读认账",
        AssistantReclaim.verify(me, me, recognition = AssistantReclaim.ME_RECOGNITION,
            wroteRecognition = true))
    check("写后回读对不上不认",
        !AssistantReclaim.verify(me, other))

    // 通话音频保护
    check("闸门全过恢复",
        CallAudioGuard.reloadVerdict(0, inCall = false, callIntent = false,
            userPaused = false, hasPermission = true, imeUp = false,
            otherRecording = false).first == CallAudioGuard.ReloadVerdict.RELOAD)
    check("还在通话退避",
        CallAudioGuard.reloadVerdict(0, inCall = true, callIntent = false,
            userPaused = false, hasPermission = true, imeUp = false,
            otherRecording = false).first == CallAudioGuard.ReloadVerdict.RETRY)
    check("退避用完交tick",
        CallAudioGuard.reloadVerdict(2, inCall = false, callIntent = false,
            userPaused = false, hasPermission = true, imeUp = true,
            otherRecording = false).first == CallAudioGuard.ReloadVerdict.GIVE_UP)
    check("用户暂停不退避",
        CallAudioGuard.reloadVerdict(0, inCall = false, callIntent = false,
            userPaused = true, hasPermission = true, imeUp = false,
            otherRecording = false).first == CallAudioGuard.ReloadVerdict.GIVE_UP)
    check("输入法在场退避",
        CallAudioGuard.reloadVerdict(1, inCall = false, callIntent = false,
            userPaused = false, hasPermission = true, imeUp = true,
            otherRecording = false).first == CallAudioGuard.ReloadVerdict.RETRY)

    // 判死闩
    check("没上闩不抑制",
        !DeadCallLatch.suppress(0L, true, listOf("closed"), listOf("ended"), false))
    check("上闩后陈旧inCall抑制",
        DeadCallLatch.suppress(1L, true, listOf("closed"), listOf("ended"), false))
    check("真连接解除抑制",
        !DeadCallLatch.suppress(1L, true, listOf("connected"), listOf("live"), false))
    check("拨号中不抑制",
        !DeadCallLatch.suppress(1L, true, listOf("closed"), listOf("ended"), true))
    check("DOM变false不抑制",
        !DeadCallLatch.suppress(1L, false, listOf("closed"), listOf("ended"), false))
    check("pc全关硬判死",
        DeadCallLatch.hardDead(true, listOf("closed", "failed"), listOf("live")))
    check("麦轨全没且无连接硬判死",
        DeadCallLatch.hardDead(true, listOf("disconnected"), listOf("ended")))
    check("连接在不判死",
        !DeadCallLatch.hardDead(true, listOf("connected"), listOf("ended")))
    check("没证据不判死",
        !DeadCallLatch.hardDead(true, emptyList(), emptyList()))

    // s263 底部流几何：输入撑高不再压工具排
    check("非键盘下边距坞座76dp", PanelFlow.contentBottomMarginDp(false, 12) == 76)
    check("键盘下边距贴边8dp", PanelFlow.contentBottomMarginDp(true, 0) == 8)
    for (h in listOf(52, 78, 104)) {
        check("输入${h}dp非键盘装得下", PanelFlow.fits(449, 83, h, false, 12))
        check("输入${h}dp键盘装得下", PanelFlow.fits(468, 79, h, true, 0))
    }
    check("堆高随输入实测走不写死",
        PanelFlow.stackHeightDp(78, false) - PanelFlow.stackHeightDp(52, false) == 26)
    // 长按不许擅自通话：陈旧inCallNow不绕开关
    check("开关关不在通话进文字态",
        WakeCallPolicy.decide(false, false, false) == WakeCallPolicy.Decision.TEXT)
    check("开关关陈旧在通话不拨",
        WakeCallPolicy.decide(true, false, false) == WakeCallPolicy.Decision.TEXT_STALE)
    check("开关开不在通话自动拨",
        WakeCallPolicy.decide(false, false, true) == WakeCallPolicy.Decision.AUTO_DIAL)
    check("真通话意图在回页恢复",
        WakeCallPolicy.decide(true, true, false) == WakeCallPolicy.Decision.RESUME)
    check("僵尸重拨陈旧状态不算意图",
        !WakeCallPolicy.canZombieRedial(true, false, false, 0))
    check("自动来源开关关被拒亲手放行",
        !WakeCallPolicy.autoSourceAllowed(CallSource.AUTO_SWITCH, false) &&
        WakeCallPolicy.autoSourceAllowed(CallSource.MANUAL_REDIAL, false))
    println("FixPoliciesTest checks=$checks failures=$failures")
    if (failures > 0) kotlin.system.exitProcess(1)
}
