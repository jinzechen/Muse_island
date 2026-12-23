package com.nailong.shell

import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.Log
import java.io.File
import java.io.FileWriter

/**
 * 守护状态的唯一一份快照（第 2 段）。主页以前三个源各说各的：文案读
 * status.txt、paused 是服务实例字段、userPaused 是静态字段，按钮更
 * 是谁都不读，写死一排——所以「已暂停录音」能和开始守护、暂停录音、
 * 停止守护三个入口同屏。现在服务每次状态变了就把整份快照发到这里，
 * 主页只读这一份，录音格和真实录音状态对不上就只剩一种可能：这份
 * 快照本身旧了，而它带时刻，主页看得出来。
 */
data class GuardSnapshot(
    val running: Boolean,        // 守护服务在跑
    val paused: Boolean,         // 用户暂停了录音
    val recording: Boolean,      // 录音器真在录
    val recordError: Boolean,
    val hasPermission: Boolean,
    val inCall: Boolean,
    val at: Long
) {
    /** 一句话状态，主页和 status.txt 共用同一句。 */
    fun line(): String = when {
        !running -> "还没开始守护"
        paused -> "已暂停录音"
        !hasPermission -> "等待录音权限"
        inCall && !recording -> "通话中，录音让了麦"
        recording -> "录音守护中"
        recordError -> "录音出错"
        else -> "守护中"
    }
}

object GuardState {
    @Volatile var snapshot: GuardSnapshot? = null
}

/** 无界面守护前台服务：常驻录音 + 焦点通知上岛 + 语音通话入口。保活见 KeepAlive。 */
private fun recUid(c: android.media.AudioRecordingConfiguration): Int = try {
    c.javaClass.getMethod("getClientUid").invoke(c) as Int
} catch (e: Exception) { -1 }

class ShellService : Service() {
    private var recorder: Recorder? = null
    private var voice: VoiceSession? = null
    private val handler = Handler(Looper.getMainLooper())
    @Volatile private var paused = false
    @Volatile var heardVoiceAt = 0L
    private var unlockReceiver: BroadcastReceiver? = null
    private var micRestore: Runnable? = null // s113键盘落下恢复防抖
    private var recCallback: android.media.AudioManager.AudioRecordingCallback? = null
    private var imeListener: ((Int) -> Unit)? = null

    private val animTick = object : Runnable {
        override fun run() {
            FocusNotif.refreshFrame(this@ShellService)
            publish()   // 主页的录音格靠这份快照，通话占麦要几秒内看得出来
            // 帧/文字本来事件推送(postOfficial/postCallFrame->listener),动画drawable自己走RenderThread;
            // 这个tick只是兜底,300ms常刷纯唤醒主线程。通话1s/空闲3s,看得见的帧率不变。
            handler.postDelayed(this, if (FocusNotif.inCallNow) 1000 else 3000)
        }
    }
    private val statusTick = object : Runnable {
        override fun run() {
            writeStatus()
            Uploader.purgeOld(this@ShellService, 55_000, recorder?.currentSegment ?: "")
            reclaimAssistant()
            SelfHeal.ensureAll(this@ShellService, "状态tick")   // 查便宜,修有冷却
            handler.postDelayed(this, 10_000)
        }
    }

    override fun onCreate() {
        super.onCreate() // App不带TTS合成,独立奶龙TTS另一条线
        RunLog.init(this)   // 幂等：Application 已经起过，这里是保险
        RunLog.i("系统", "守护服务起来了，常驻网页壳和录音守护跟着起")
        FocusNotif.callPriority = false
        voice = VoiceSession(this)
        ChatSync.startPoller(this, object : ChatSync.Push {
            override fun onReply(text: String) { voice?.deliverPush(text) }
            override fun onStatus(text: String) { voice?.applyStatus(text) }
        })
        WebCapsule.get(this).start() // 内置网页壳：官网胶囊实时同步主线
        SelfHeal.ensureAll(this, "守护起来")   // 强停后被拉回来,无障碍和岛在这一步补
        recorder = Recorder(this, object : Recorder.WakeListener {
            override fun onWakeCandidate() { Log.i(TAG, "wake candidate (energy)") }
            override fun onVoice() {
                heardVoiceAt = System.currentTimeMillis()
                Log.i(TAG, "听到你说话了")
            }
        })
        // 键盘起来就让麦：输入法语音输入和守护录音抢同一支麦，
        // 用户真机反馈键盘里语音输入不了。键盘落下再恢复（暂停/通话
        // 的闸在 ACTION_START 里，不会偷偷恢复）。
        // s113键盘让麦:任一输入法窗在场(含语音面板/悬浮键盘)就让,
        // 不再只认贴底>80dp;落下等3.5秒防抖+复查无IME/无他人录音才恢复,
        // 收键盘立刻用语音消息不被抢麦。监听配对移除防重建重复触发。
        imeListener?.let { ImeWatch.listeners.remove(it) }
        val listener: (Int) -> Unit = { h ->
            val up = ImeWatch.anyImeWindow || h > 80 * resources.displayMetrics.density
            if (up) {
                micRestore?.let { handler.removeCallbacks(it) }; micRestore = null
                WebCapsule.get(this).micYieldForKeyboard(true)
                recorder?.stop(); RunLog.i("键盘", "输入法在场,守护录音+通话麦让给输入法")
            } else {
                micRestore?.let { handler.removeCallbacks(it) }
                val r = Runnable {
                    micRestore = null
                    val otherRec = try {
                        (getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager)
                            .activeRecordingConfigurations.any {
                                recUid(it) != android.os.Process.myUid() }
                    } catch (e: Exception) { false }
                    if (ImeWatch.anyImeWindow || otherRec) {
                        RunLog.i("键盘", "恢复防抖复查:输入法/他人录音还在,不抢麦")
                    } else {
                        WebCapsule.get(this).micYieldForKeyboard(false)
                        if (!userPaused && hasRecordPermission() && !FocusNotif.inCallNow) {
                            recorder?.start(); RunLog.i("键盘", "键盘落下防抖过,守护录音恢复,通话麦接回")
                        }
                    }
                }
                micRestore = r; handler.postDelayed(r, 3500)
            }
        }
        imeListener = listener; ImeWatch.listeners.add(listener)
        // s113所有权让麦:别的uid一开始录音立刻停守护+让通话麦,
        // 不等键盘信号(输入法语音常以变矮面板出现,高度信号会误判落下)
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
            val cb = object : android.media.AudioManager.AudioRecordingCallback() {
                override fun onRecordingConfigChanged(
                    configs: MutableList<android.media.AudioRecordingConfiguration>) {
                    val other = configs.any { recUid(it) != android.os.Process.myUid() }
                    if (other) handler.post {
                        recorder?.stop()
                        WebCapsule.get(this@ShellService).micYieldForKeyboard(true)
                        RunLog.i("键盘", "别的App/输入法开始录音,守护+通话麦立刻让行")
                    }
                }
            }
            recCallback = cb; am.registerAudioRecordingCallback(cb, handler)
        } catch (e: Exception) { Log.w(TAG, "rec callback", e) }
        // s115锁屏撤岛:SCREEN_OFF无条件藏(覆盖锁屏延迟),SCREEN_ON按
        // isKeyguardLocked判,USER_PRESENT恢复+踢队列。通话锁屏不断话。
        try {
            val recv = object : BroadcastReceiver() {
                override fun onReceive(c: Context?, i: Intent?) {
                    when (i?.action) {
                        Intent.ACTION_SCREEN_OFF -> {
                            IslandGate.setLockHidden(true, "SCREEN_OFF")
                            try { getSystemService(android.app.NotificationManager::class.java)
                                .cancel(FocusNotif.NOTIF_ID) } catch (ignored: Exception) {}
                        }
                        Intent.ACTION_SCREEN_ON ->
                            IslandGate.setLockHidden(LockGate.isKeyguardShowing(this@ShellService), "SCREEN_ON")
                        Intent.ACTION_USER_PRESENT -> {
                            IslandGate.setLockHidden(false, "USER_PRESENT")
                            RunLog.i("锁屏", "解锁了,岛恢复,队列接着发")
                            SendQueue.kick("user-present")
                        }
                    }
                }
            }
            registerReceiver(recv, IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF); addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
            })
            unlockReceiver = recv
            if (LockGate.isKeyguardShowing(this)) IslandGate.setLockHidden(true, "守护起来时已锁屏")
        } catch (e: Exception) { Log.w(TAG, "lock receiver", e) }
        publish()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: ACTION_START
        if (ACTION_STOP == action) {
            KeepAlive.setEnabled(this, false)
            recorder?.stop()
            voice?.endCall()
            publish(running = false)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        when (action) {
            ACTION_PAUSE -> { paused = true; userPaused = true; recorder?.stop()
                RunLog.i("按钮", "你暂停了录音守护，我不会偷偷恢复") }
            ACTION_RESUME -> { userPaused = false; paused = false
                RunLog.i("按钮", "你恢复了录音守护")
                if (hasRecordPermission() && !FocusNotif.inCallNow) recorder?.start() }
            ACTION_MIC_OFF -> { recorder?.stop(); RunLog.i("系统", "麦克风让出去了，守护录音先停") }
            ACTION_SCAN -> {
                Log.i(TAG, "scan window button pressed"); VoiceSession.wake()
                val result = NailongAccessibilityService.scanNow(this)
                FocusNotif.postStatusForce(this, "说话中", result)
                voice?.speak(result)
            }
            ACTION_WAKE -> {
              if (LockGate.blocked(this, "ACTION_WAKE")) {
                // 锁屏不进会话、不拨通话、不停守护录音去开麦；通话中锁屏也不强挂
              } else {
                RunLog.i("唤醒", "收到唤醒（电源键/岛），我停守护录音、把长按页拉起来" +
                    " | 通话中=" + FocusNotif.inCallNow)
                recorder?.stop()
                // 不在这里点电话:会话onShow点一次,双点会取消连接中通话致失败
                FocusNotif.callPriority = true
                FocusNotif.callPriorityAt = System.currentTimeMillis()
                FocusNotif.postStatus(this, "听你说话", "奶龙在，听你说。", true)
                WakeRouter.wake(this, "电源键/岛") // s148:失败修复重试+兜底,绝不擅自拨号
              }
            }
            else -> {
                // 用户明确暂停过录音,守护重启也不许偷偷恢复
                paused = userPaused
                // 通话中守护重启也不开录音抢麦，通话结束的 ACTION_START 会再来
                if (!userPaused && hasRecordPermission() && !FocusNotif.inCallNow) recorder?.start()
            }
        }
        // 只留圆形自绘岛：前台服务用普通通知，旧超级岛通知取消掉
        try {
            getSystemService(android.app.NotificationManager::class.java)
                .cancel(FocusNotif.NOTIF_ID)
        } catch (ignored: Exception) {}
        val notif = FocusNotif.buildPlain(this)
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(FocusNotif.FGS_ID, notif,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(FocusNotif.FGS_ID, notif)
            }
        } catch (e: Exception) {
            Log.w(TAG, "FGS fallback", e)
            startForeground(FocusNotif.FGS_ID, notif)
        }
        KeepAlive.scheduleWatchdog(this)
        handler.removeCallbacks(statusTick)
        handler.post(statusTick)
        handler.removeCallbacks(animTick)
        handler.post(animTick)
        publish()
        return START_STICKY
    }

    private fun hasRecordPermission(): Boolean =
            checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
                    PackageManager.PERMISSION_GRANTED

    @Volatile private var assistantLastWriteAt = 0L
    @Volatile private var assistantHoldUntil = 0L
    @Volatile private var assistantLastNote = ""

    /**
     * Maple 会自动抢回默认助理，软重启还会单独把
     * voice_interaction_service 冲回小爱。旧版只看 assistant，
     * 它还是奶龙就不动手，后半截一直分叉没人补。现在两个都看，
     * 规矩在 [AssistantReclaim]，带桩测。状态没变就安静，不每
     * 十秒刷日志；真动手那次把写前、写后回读都记全。
     *
     * 边界明说：这段分不清系统冲的、Maple 抢的和用户亲手换的。
     * 用户想换回小爱，得先停奶龙守护，守护停了这里就不跑了。
     */
    private fun reclaimAssistant() {
        fun read(key: String): Pair<String?, Boolean> = try {
            Settings.Secure.getString(contentResolver, key) to false
        } catch (e: Exception) { null to true }
        fun note(msg: String, warn: Boolean = true) {
            if (msg == assistantLastNote) return
            assistantLastNote = msg
            if (warn) RunLog.w("系统", msg) else RunLog.i("系统", msg)
        }
        try {
            val now = System.currentTimeMillis()
            val (assistant, aFailed) = read(AssistantReclaim.KEY_ASSISTANT)
            val (voice, vFailed) = read(AssistantReclaim.KEY_VOICE)
            val plan = AssistantReclaim.plan(assistant, voice, aFailed || vFailed,
                now, assistantLastWriteAt, assistantHoldUntil)
            when (plan.action) {
                AssistantReclaim.Action.NONE -> assistantLastNote = ""
                AssistantReclaim.Action.NO_WRITE, AssistantReclaim.Action.WAIT ->
                    note(plan.reason + " | assistant=" + (assistant ?: "空") +
                        " voice_interaction_service=" + (voice ?: "空"))
                AssistantReclaim.Action.HOLD_OFF -> {
                    assistantHoldUntil = now + AssistantReclaim.HOLD_OFF_MS
                    note(plan.reason + " | assistant=" + (assistant ?: "空") +
                        " voice_interaction_service=" + (voice ?: "空"))
                }
                AssistantReclaim.Action.WRITE -> {
                    val okA = Settings.Secure.putString(contentResolver,
                        AssistantReclaim.KEY_ASSISTANT, AssistantReclaim.ME)
                    val okV = Settings.Secure.putString(contentResolver,
                        AssistantReclaim.KEY_VOICE, AssistantReclaim.ME)
                    assistantLastWriteAt = now
                    val (rbA, rbAFailed) = read(AssistantReclaim.KEY_ASSISTANT)
                    val (rbV, rbVFailed) = read(AssistantReclaim.KEY_VOICE)
                    val accepted = AssistantReclaim.verify(rbA, rbV, rbAFailed || rbVFailed)
                    val line = plan.reason +
                        " | 写前 assistant=" + (assistant ?: "空") +
                        " voice_interaction_service=" + (voice ?: "空") +
                        " | putString=" + okA + "/" + okV +
                        " | 写后回读 assistant=" + (rbA ?: "空") +
                        " voice_interaction_service=" + (rbV ?: "空")
                    if (accepted) {
                        Log.i(TAG, "assistant reclaimed: " + plan.diverged)
                        WakeRouter.repairBinding(this, "守护写回助理键后主动重绑")
                        note(line + " | 系统认了，两个都指奶龙。" +
                            "想换回小爱先停奶龙守护，不然这里十秒内会写回来", warn = false)
                    } else {
                        assistantHoldUntil = now + AssistantReclaim.HOLD_OFF_MS
                        note(line + " | 回读不一致，系统没认，我停手十分钟不打架")
                    }
                }
            }
        } catch (e: Exception) { Log.w(TAG, "reclaimAssistant", e) }
    }

    fun statusLine(): String = publish().line()

    /** 把当前实情整份发出去。动作处理完、状态 tick、销毁都调，不靠谁记得。 */
    private fun publish(running: Boolean = true): GuardSnapshot {
        val snap = GuardSnapshot(running, paused, recorder?.isRunning() == true,
            recorder?.lastError == true, hasRecordPermission(),
            FocusNotif.inCallNow, System.currentTimeMillis())
        GuardState.snapshot = snap
        return snap
    }

    private fun writeStatus() {
        try {
            val f = File(filesDir, "status.txt")
            FileWriter(f).use { w ->
                w.write("state=" + statusLine() + "\n")
                w.write("recording=" + (recorder?.isRunning() == true) + "\n")
                w.write("bytes=" + (recorder?.bytesWritten ?: 0) + "\n")
                w.write("segment=" + (recorder?.currentSegment ?: "") + "\n")
                w.write("voice=" + voice?.state() + "\n")
                w.write("heardVoiceAt=" + heardVoiceAt + "\n")
                // 听到的原话不落盘（十四问）：status.txt 只留长度，
                // 主界面本来也只读 state= 那一行
                w.write("lastHeardLen=" + (voice?.lastHeard?.length ?: 0) + "\n")
                w.write("time=" + System.currentTimeMillis() + "\n")
            }
        } catch (e: Exception) {
            Log.w(TAG, "writeStatus", e)
        }
    }

    /** 划掉最近任务(2026-12-21 用户:后台关了你也跟着关)。stopWithTask
     *  已明写 false、前台服务+START_STICKY 原本就有,HyperOS 照杀进程的
     *  话这句是最后遗言:记日志、排 1.5 秒闹钟拉回来,不 stopSelf。 */
    override fun onTaskRemoved(rootIntent: Intent?) {
        RunLog.w("系统", "你把奶龙从最近任务划掉了,守护不该跟着关 | 守护开关=" +
            KeepAlive.isEnabled(this) + " 通话=" + FocusNotif.inCallNow)
        RunLog.flushSync()
        KeepAlive.scheduleRestartSoon(this, 1_500)
        KeepAlive.scheduleWatchdog(this)
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        try { unlockReceiver?.let { unregisterReceiver(it) } } catch (ignored: Exception) {}
        try { recCallback?.let { (getSystemService(Context.AUDIO_SERVICE)
            as android.media.AudioManager).unregisterAudioRecordingCallback(it) } } catch (ignored: Exception) {}
        imeListener?.let { ImeWatch.listeners.remove(it) }
        unlockReceiver = null
        RunLog.w("系统", "守护服务被销毁了，看门狗到点会把我拉回来")
        RunLog.flushSync()
        handler.removeCallbacks(statusTick)
        handler.removeCallbacks(animTick)
        recorder?.stop()
        publish(running = false)
        KeepAlive.scheduleRestartSoon(this, 3_000)   // 你亲手停的已关开关,这里自动跳过
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val TAG = "NailongShell"
        const val ACTION_START = "com.nailong.shell.START"
        const val ACTION_PAUSE = "com.nailong.shell.PAUSE"
        const val ACTION_WAKE = "com.nailong.shell.WAKE"
        const val ACTION_STOP = "com.nailong.shell.STOP"
        const val ACTION_SCAN = "com.nailong.shell.SCAN"
        const val ACTION_MIC_OFF = "com.nailong.shell.MIC_OFF"
        const val ACTION_RESUME = "com.nailong.shell.RESUME"
        @Volatile var userPaused = false
    }
}
