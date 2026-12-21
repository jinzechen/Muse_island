package io.github.jinzechen.museisland

import android.content.Context
import android.os.Handler
import android.os.Looper

/**
 * 通话三键的唯一一份逻辑（第 2 段从 AssistantSession 抽出来，整屏通话页
 * 和长按页共用）。抽取时第 1 段的规矩一条没改：挂断只认回执、没回执
 * 不关页面不装没事；暂停/静音先翻界面、JS 结果回来对账、没生效翻
 * 回去。两处界面各写一份的话，迟早有一份忘了回执，16:14 那个假挂断
 * 就会从新页面回来。
 *
 * 界面差异全走 [Ui]：长按页把话写进对话流、挂不断就露出网页；
 * 通话页把话写在状态行、挂不断就回长按页的网页态亲手挂。
 */
object CallControls {
    interface Ui {
        fun tell(msg: String)
        /** 暂停/静音的真状态变了，界面照 IslandPhase 重画三键。 */
        fun syncDock()
        /** 回执到了（或拨号取消了），这个界面可以收了。 */
        fun onEnded()
        /** 12 秒没等到回执，通话还连着：给亲手挂的出口，页面不许装没事。 */
        fun onHangUpFailed()
    }

    private val h = Handler(Looper.getMainLooper())
    @Volatile private var hangupPending = false

    fun toggleHold(ctx: Context, ui: Ui) {
        RunLog.i("按钮", "你点了" + if (IslandPhase.holdOn) "继续听" else "暂停听")
        val prevHold = IslandPhase.holdOn
        val prevMuted = IslandPhase.micMuted
        IslandPhase.holdOn = !prevHold
        ui.syncDock()
        apply(ctx, ui, prevHold, prevMuted,
            if (IslandPhase.holdOn) "暂停了，通话还连着，你点继续听我再回来。" else "回来了，在听。",
            if (IslandPhase.holdOn) "暂停" else "继续听")
    }

    fun toggleMute(ctx: Context, ui: Ui) {
        RunLog.i("按钮", "你点了" + if (IslandPhase.micMuted) "开麦" else "静音")
        val prevHold = IslandPhase.holdOn
        val prevMuted = IslandPhase.micMuted
        IslandPhase.micMuted = !prevMuted
        ui.syncDock()
        apply(ctx, ui, prevHold, prevMuted, null,
            if (IslandPhase.micMuted) "静音" else "开麦")
    }

    /**
     * 先翻界面给即时反应，JS 结果回来对账。麦轨死了、增益没设上，界面
     * 翻回去并把页面状态也重新对齐，不许开关样子和真轨道长期不一致。
     * 连点时只认最后一次的目标值，旧回调不许翻新状态。
     */
    private fun apply(
        ctx: Context, ui: Ui, prevHold: Boolean, prevMuted: Boolean,
        okMsg: String?, failWhat: String
    ) {
        val wantHold = IslandPhase.holdOn
        val wantMuted = IslandPhase.micMuted
        WebCapsule.get(ctx).applyCallControl(wantHold, wantMuted) { r ->
            h.post {
                if (IslandPhase.holdOn != wantHold || IslandPhase.micMuted != wantMuted)
                    return@post   // 用户又点了，新一轮会自己对账
                if (r.startsWith("ok=1")) {
                    if (okMsg != null) ui.tell(okMsg)
                } else {
                    IslandPhase.holdOn = prevHold
                    IslandPhase.micMuted = prevMuted
                    ui.syncDock()
                    // 页面可能已经半应用了（增益设了、麦没轨），把旧状态重新推一遍
                    WebCapsule.get(ctx).applyCallControl(prevHold, prevMuted) { }
                    RunLog.w("通话", failWhat + "没生效，界面翻回去了 | JS=" + r.take(200))
                    ui.tell(failWhat + "没生效，页面那边没确认（多半是麦克风轨还没拿到活的，" +
                        "比如还没接通，或者轨已经死了）。开关我翻回去了，没装切成功。")
                }
            }
        }
    }

    /**
     * 挂断只认回执（第 23 条）。动手前只说在挂，WebCapsule 等轮询确认
     * 通话真结束才回报 ended，那时界面才说挂了、才收。没等到回执就
     * 留在原地明说，暂停/静音保持原样——挂不断还把用户的麦偷偷打开，
     * 比挂不断本身更坏。
     */
    fun hangUp(ctx: Context, ui: Ui) {
        if (hangupPending) {
            ui.tell("还在挂，等官网确认断了我再关。")
            return
        }
        RunLog.i("按钮", "你点了挂断 | 通话=" + IslandState.inCallNow +
            " 界面状态=" + Surface.current)
        hangupPending = true
        if (IslandState.inCallNow) ui.tell("我在挂，等官网确认这通真断了我再关页面。")
        WebCapsule.get(ctx).hangUp { result ->
            h.post {
                hangupPending = false
                when {
                    result.startsWith("ended") -> {
                        ui.tell("挂了，官网那边确认结束了，我回岛上守着。")
                        ui.syncDock(); ui.onEnded()
                    }
                    result.startsWith("failed") -> {
                        RunLog.w("通话", "挂断没回执，页面留着并露出网页通话层让你亲手挂 | " +
                            result.take(200))
                        ui.tell("没挂断。我试了几次、等了 12 秒，官网那边还说通话连着，" +
                            "我不关页面装没事。网页我露出来了，你点官网的挂断钮亲手挂一下，" +
                            "日志里记了每一次点了谁。")
                        ui.onHangUpFailed()
                    }
                    result.startsWith("cancelled-dialing") -> {
                        ui.tell("拨号取消了，还没接通。要是它还是迟到接通，我会自动挂掉。")
                        ui.syncDock(); ui.onEnded()
                    }
                    else -> { ui.syncDock(); ui.onEnded() }
                }
            }
        }
    }
}
