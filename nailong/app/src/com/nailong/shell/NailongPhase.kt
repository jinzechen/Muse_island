package com.nailong.shell

import android.util.Log
import kotlin.math.max
import kotlin.math.min

/**
 * 单一 Phase 状态源（2026-12-21 长按页工程实施第二段）。
 *
 * 思路学 Prism（无许可证，只学思路、代码自己写）：岛和长按页不再各猜
 * 各的状态，都读这里的一份快照。官网状态文字原样保留在 statusText 里，
 * Phase 只是把「连接/聆听/思考/说话/分析/错误」这档粗状态算清楚，
 * 绝不拿本地词覆盖官网文字。
 *
 * 诚实原则（学 Handy，只学做法）：真电平样本没到就不装在听。通话已
 * 接通但桥上一包电平都没来过时，档位停在 CONNECTING 并在 label 里
 * 明说「等声音」，不画假波形、不报假聆听。
 */
enum class Phase { IDLE, CONNECTING, LISTENING, THINKING, SPEAKING, ANALYZING, ERROR }

data class PhaseSnapshot(
    val phase: Phase,
    val statusText: String,   // 官网原样文字（没有才退回 curState），岛显示的就是它
    val label: String,        // 长按页给人看的一句话，可以比官网文字更具体
    val inCall: Boolean,
    val levelsFresh: Boolean
)

object NailongPhase {
    private const val TAG = "NailongPhase"

    /** 用户明确要通话（长按/点岛回页）到明确挂断为止。收起不清除。 */
    @Volatile var callIntent = false
    @Volatile var analyzingUntil = 0L
    @Volatile var errorReason = ""        // WebCapsule 健康状态写进来，空=健康或未知
    @Volatile var textSentAt = 0L        // 文字/chip 已真发进官网的时刻
    @Volatile var holdOn = false          // 暂停听（Hold）：麦和远端轨都停
    @Volatile var micMuted = false        // 静音：只停麦
    @Volatile private var lastLogged = ""

    fun snapshot(): PhaseSnapshot {
        val now = System.currentTimeMillis()
        val inCall = FocusNotif.inCallNow
        // 唯一一份「官网状态现在算什么」：过期、空闲、读不到都回常态，
        // 岛和长按页读同一句，不再各留一份旧值（规矩在 OfficialStatusPolicy）
        val status = OfficialStatusPolicy.display(FocusNotif.officialText,
            FocusNotif.officialAt, now, inCall)
        val fresh = AudioLevels.fresh(now)
        val phase: Phase
        val label: String
        when {
            now < analyzingUntil -> {
                phase = Phase.ANALYZING; label = "正在看你现在的窗口…"
            }
            errorReason.isNotEmpty() && errorReason != "ok" && (callIntent || inCall) && !inCall -> {
                phase = Phase.ERROR; label = "官网还没连上，我在自动重试"
            }
            inCall && holdOn -> { phase = Phase.LISTENING; label = "暂停中，通话还连着" }
            inCall && FocusNotif.callMicDead -> {
                // 麦没信号不许说在听:心跳正在核,核死会自动重拨
                phase = Phase.CONNECTING; label = "麦克风没接上，我在核这通电话…"
            }
            inCall && AudioLevels.everSeen && fresh && AudioLevels.remoteRms > 0.008f -> {
                phase = Phase.SPEAKING; label = "奶龙在说话"
            }
            inCall && now - FocusNotif.captionSpeakingAt in 0..2000 -> {
                phase = Phase.SPEAKING; label = "奶龙在说话"
            }
            inCall && !AudioLevels.everSeen -> {
                // 接通了但电平桥一包没来：如实说等声音，不装聆听
                phase = Phase.CONNECTING; label = "通话接通了，等声音过来…"
            }
            inCall -> {
                phase = Phase.LISTENING
                label = if (micMuted) "你静音了，我听不到你" else "在听你说话"
            }
            callIntent -> { phase = Phase.CONNECTING; label = "正在接通奶龙…" }
            textSentAt > 0 && textSentAt > FocusNotif.captionAt && now - textSentAt < 90000 -> {
                phase = Phase.THINKING; label = "奶龙在想…"
            }
            status.contains("思考") || status.contains("分析中") -> {
                phase = Phase.THINKING; label = status
            }
            else -> { phase = Phase.IDLE; label = status }
        }
        val key = phase.name + "/" + inCall + "/" + fresh
        if (key != lastLogged) {
            lastLogged = key
            Log.i(TAG, "phase=" + phase + " inCall=" + inCall + " intent=" + callIntent +
                " levelsFresh=" + fresh + " everSeen=" + AudioLevels.everSeen +
                " status=\"" + status + "\"")
        }
        return PhaseSnapshot(phase, status, label, inCall, fresh)
    }
}

/**
 * 真电平（2026-12-21 第一段）：官网页面里 AnalyserNode 双路 RMS 加频段
 * 小包 30Hz 过桥到这里。没有样本就是没有，波形和边缘光都只认这里的数，
 * 绝不生成正弦或随机数充数。
 *
 * 校准收官段换了（03 逆向第 8 节）：旧版三个写死锚点把正常说话压在
 * 0.3 上下，要喊光才出来。现在噪声底自适应加 dB 对数（AdaptiveLevel，
 * 纯逻辑带桩测），麦和远端各一条；上升 100ms、下降 400ms 的包络
 * 跟随留着。原始 RMS 分布真机还没攒到（探针缺口），参数按量级定、
 * 偏灵敏，30 秒分布那行现在还带上底和门槛，下一通就能对账。
 */
object AudioLevels {
    private const val TAG = "NailongLevels"
    const val BANDS = 16

    @Volatile var micRms = 0f
    @Volatile var micPeak = 0f   // getFloatTimeDomainData 窗口真峰值，能量条用它（十四问集成补的桥）
    @Volatile var remoteRms = 0f
    @Volatile var remotePeak = 0f
    @Volatile var lastAt = 0L
    @Volatile var zeroSince = 0L      // 双路精确为零从什么时候起(轨没了的样子)
    @Volatile var micZeroSince = 0L
    @Volatile var everSeen = false
    @Volatile var packets = 0L
    @Volatile var bandSource = ""          // "mic" / "remote"，频段来自更响的那一路
    private val micCurve = AdaptiveLevel.mic()
    private val remoteCurve = AdaptiveLevel.remote()
    private val bands = FloatArray(BANDS)
    private val bandShown = FloatArray(BANDS)

    // 包络状态（UI 线程读、桥线程写，float 读写原子，够用了）
    @Volatile private var micEnv = 0f
    @Volatile private var remoteEnv = 0f
    @Volatile private var envAt = 0L
    @Volatile private var firstPacketAt = 0L
    @Volatile private var gapCount = 0L    // 相邻包间隔 >100ms 的次数，丢包率的真数字

    fun fresh(now: Long = System.currentTimeMillis()): Boolean =
        lastAt > 0 && now - lastAt < 350

    // RMS 分布窗口（0.5.0 探针补法）：原始 RMS 以前只进 logcat，拉日志时早滚没了，
    // 光圈锚点只能拍脑袋。现在双路各攒 30 秒算分位数落盘，下一通真机通话自然
    // 就有分布，安静底噪读 p10、正常说话看 p50–p90、大声看 p99。
    private val winLock = Any()
    private val micWin = ArrayList<Float>()
    private val remoteWin = ArrayList<Float>()
    private var winMicPeak = 0f
    private var winRemotePeak = 0f
    private var winSince = 0L

    private fun quantiles(v: ArrayList<Float>): String {
        if (v.isEmpty()) return "-"
        val a = v.sorted()
        fun q(p: Double): Float = a[((a.size - 1) * p).toInt().coerceIn(0, a.size - 1)]
        return String.format(java.util.Locale.US, "p10=%.4f p50=%.4f p90=%.4f p99=%.4f",
            q(0.10), q(0.50), q(0.90), q(0.99))
    }

    private fun feedWindow(now: Long, mic: Float, remote: Float, micPk: Float, remotePk: Float) {
        synchronized(winLock) {
            if (winSince == 0L) winSince = now
            micWin.add(mic); remoteWin.add(remote)
            if (micPk > winMicPeak) winMicPeak = micPk
            if (remotePk > winRemotePeak) winRemotePeak = remotePk
            val span = now - winSince
            if (span >= 30000 && micWin.size >= 30) {
                RunLog.i("通话", "RMS 30秒分布 mic " + quantiles(micWin) +
                    String.format(java.util.Locale.US, " peak=%.3f", winMicPeak) +
                    " | remote " + quantiles(remoteWin) +
                    String.format(java.util.Locale.US, " peak=%.3f", winRemotePeak) +
                    " | n=" + micWin.size + " hz=" +
                    String.format(java.util.Locale.US, "%.1f", micWin.size * 1000f / span) +
                    " 通话=" + FocusNotif.inCallNow + " 暂停=" + NailongPhase.holdOn +
                    " 静音=" + NailongPhase.micMuted +
                    String.format(java.util.Locale.US,
                        " | 噪声底 mic=%.4f 门槛=%.4f remote=%.4f 门槛=%.4f",
                        micCurve.floor, micCurve.gate(), remoteCurve.floor, remoteCurve.gate()))
                micWin.clear(); remoteWin.clear()
                winMicPeak = 0f; winRemotePeak = 0f; winSince = now
            } else if (span >= 90000) {
                // 包太稀（屏外节流 1Hz）凑不出一窗就丢掉重攒，别把几分钟混成一窗
                micWin.clear(); remoteWin.clear()
                winMicPeak = 0f; winRemotePeak = 0f; winSince = now
            }
        }
    }

    /** 桥回调：JS setInterval 33ms 一包。bandsCsv 是 16 个 0..1 频段值。 */
    fun onPacket(mic: Double, remote: Double, bandsCsv: String, source: String,
                 peak: Double = 0.0, remotePeak: Double = 0.0) {
        val now = System.currentTimeMillis()
        if (!everSeen) {
            everSeen = true; firstPacketAt = now
            Log.i(TAG, "first level packet mic=" + mic + " remote=" + remote + " src=" + source)
        } else if (lastAt > 0 && now - lastAt > 100) gapCount++
        lastAt = now; packets++
        if (mic == 0.0 && remote == 0.0) { if (zeroSince == 0L) zeroSince = now }
        else zeroSince = 0L
        if (mic == 0.0) { if (micZeroSince == 0L) micZeroSince = now } else micZeroSince = 0L
        micRms = mic.toFloat().coerceIn(0f, 1f)
        micPeak = peak.toFloat().coerceIn(0f, 1f)
        remoteRms = remote.toFloat().coerceIn(0f, 1f)
        this.remotePeak = remotePeak.toFloat().coerceIn(0f, 1f)
        // 底只吃真样本：静音/暂停时麦是被关的零，喂进去会把底拖没
        if (!NailongPhase.micMuted && !NailongPhase.holdOn) micCurve.feed(micRms)
        if (!NailongPhase.holdOn) remoteCurve.feed(remoteRms)
        feedWindow(now, micRms, remoteRms, micPeak, remotePeak.toFloat().coerceIn(0f, 1f))
        bandSource = source
        try {
            val parts = bandsCsv.split(',')
            for (i in 0 until min(BANDS, parts.size))
                bands[i] = parts[i].toFloatOrNull()?.coerceIn(0f, 1f) ?: 0f
        } catch (ignored: Exception) {}
        if (packets % 900L == 0L) {   // 约每 30 秒一行，装机验收直接读
            val secs = max(1L, (now - firstPacketAt) / 1000)
            Log.i(TAG, "levels packets=" + packets + " hz=" +
                String.format("%.1f", packets.toFloat() / secs) +
                " gaps>100ms=" + gapCount + " mic=" + micRms + " remote=" + remoteRms)
        }
    }

    private fun follow(cur: Float, target: Float, dtMs: Long): Float {
        // 上升 100ms、下降 400ms（orb-ui 的包络参数），按真实间隔算系数
        val tau = if (target > cur) 100.0 else 400.0
        val k = (1.0 - kotlin.math.exp(-dtMs / tau)).toFloat()
        return cur + (target - cur) * k.coerceIn(0f, 1f)
    }

    /** UI 每帧调：推进包络。电平不新鲜时目标归零，画面自己落回去，不冻结假装。 */
    fun tickEnvelope(): Float {
        val now = System.currentTimeMillis()
        val dt = if (envAt == 0L) 33L else (now - envAt).coerceIn(1L, 250L)
        envAt = now
        val live = fresh(now)
        val micT = if (live && !NailongPhase.micMuted && !NailongPhase.holdOn)
            micCurve.level(micRms) else 0f
        val remT = if (live && !NailongPhase.holdOn)
            remoteCurve.level(remoteRms) else 0f
        micEnv = follow(micEnv, micT, dt)
        remoteEnv = follow(remoteEnv, remT, dt)
        for (i in 0 until BANDS)
            bandShown[i] = follow(bandShown[i], if (live) bands[i] else 0f, dt)
        return max(micEnv, remoteEnv)
    }

    /** 麦的自适应安静门槛（对视爆笑的安静门用，04 第 5 节）：
     *  底跟着环境走，吵地方底噪不算说话，正常说话稳稳在门槛上。 */
    fun micGate(): Float = micCurve.gate()

    fun micShown(): Float = micEnv
    fun remoteShown(): Float = remoteEnv
    fun band(i: Int): Float = bandShown[i.coerceIn(0, BANDS - 1)]
}
