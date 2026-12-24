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
            callAudioTransition()   // s252 通话进出统一状态机，1 秒内发现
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
            callAudioReconcile()   // s252 兜底对账：该录没录就补，不靠散落发送
            SelfHeal.ensureAll(this@ShellService, "状态tick")   // 查便宜,修有冷却
            handler.postDelayed(this, 10_000)
        }
    }

    override fun onCreate() {
        super.onCreate() // App不带TTS合成,独立奶龙TTS另一条线
        RunLog.init(this)   // 幂等：Application 已经起过，这里是保险
        userPaused = AppPrefs.userPaused(this)   // s276 暂停持久化，进程重启不丢
        paused = userPaused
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
                        // s276:无通话绝不接回通话麦(23:24造麦源头),只释放残留
                        if (WebCapsule.get(this).hasLiveCallForUi()) // s277假通话不接回页面麦
                            WebCapsule.get(this).micYieldForKeyboard(false)
                        else WebCapsule.get(this).releasePageMicIfNoCall("键盘落下无通话")
                        if (KeepAlive.isEnabled(this) && !userPaused && !paused &&
                            hasRecordPermission() && !FocusNotif.inCallNow) {
                            recorder?.start(); RunLog.i("键盘", "键盘落下防抖过,守护录音恢复")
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
                            scheduleAssistantReconcile("解锁")   // s252 学 onUserUnlocking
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
        // s252 助理对账事件触发：三键任一变化就排梯度复查（学 XGoogle
        // 三事件触发的 App 层等价物；我们自己写回也会触发，梯度里
        // plan=NONE 就安静，不打架）。解锁/守护起来同样排梯度。
        try {
            val obs = object : android.database.ContentObserver(handler) {
                override fun onChange(selfChange: Boolean, uri: android.net.Uri?) {
                    scheduleAssistantReconcile("助理键变化")
                }
            }
            assistantObserver = obs
            for (key in listOf(AssistantReclaim.KEY_ASSISTANT, AssistantReclaim.KEY_VOICE,
                    AssistantReclaim.KEY_RECOGNITION)) {
                contentResolver.registerContentObserver(
                    Settings.Secure.getUriFor(key), false, obs)
            }
        } catch (e: Exception) { Log.w(TAG, "assistant observer", e) }
        scheduleAssistantReconcile("守护起来")
        // s252 通话音频路由信号：模式/SCO/设备变化只记日志并重置
        // 恢复计时，绝不直接抢麦（学 XGoogle 多路信号进保护态）。
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
            if (Build.VERSION.SDK_INT >= 31) {
                val l = android.media.AudioManager.OnModeChangedListener { mode ->
                    RunLog.i("通话", "音频模式变了 mode=" + mode +
                        " 通话=" + FocusNotif.inCallNow + "，恢复计时重置")
                    if (!FocusNotif.inCallNow) scheduleCallAudioReload("音频模式变化", 0)
                }
                modeListener = l; am.addOnModeChangedListener(mainExecutor, l)
            }
            val devCb = object : android.media.AudioDeviceCallback() {
                override fun onAudioDevicesAdded(added: Array<out android.media.AudioDeviceInfo>?) {
                    RunLog.i("通话", "音频设备接入 " + (added?.size ?: 0) +
                        " 个，通话=" + FocusNotif.inCallNow + "，不抢麦")
                    if (!FocusNotif.inCallNow) scheduleCallAudioReload("音频设备接入", 0)
                }
                override fun onAudioDevicesRemoved(removed: Array<out android.media.AudioDeviceInfo>?) {
                    RunLog.i("通话", "音频设备拔出 " + (removed?.size ?: 0) +
                        " 个，通话=" + FocusNotif.inCallNow + "，不抢麦")
                    if (!FocusNotif.inCallNow) scheduleCallAudioReload("音频设备拔出", 0)
                }
            }
            audioDeviceCallback = devCb; am.registerAudioDeviceCallback(devCb, handler)
            val scoRecv = object : BroadcastReceiver() {
                override fun onReceive(c: Context?, i: Intent?) {
                    val state = i?.getIntExtra(
                        android.media.AudioManager.EXTRA_SCO_AUDIO_STATE, -1)
                    RunLog.i("通话", "蓝牙 SCO 状态=" + state +
                        " 通话=" + FocusNotif.inCallNow + "，不抢麦")
                    if (!FocusNotif.inCallNow) scheduleCallAudioReload("蓝牙SCO变化", 0)
                }
            }
            scoReceiver = scoRecv
            registerReceiver(scoRecv, IntentFilter(
                android.media.AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED))
        } catch (e: Exception) { Log.w(TAG, "audio route listeners", e) }
        publish()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: ACTION_START
        if (ACTION_STOP == action) {
            KeepAlive.setEnabled(this, false)
            userPaused = true; paused = true; AppPrefs.setUserPaused(this, true)
            recorder?.stop()
            WebCapsule.get(this).releasePageMicIfNoCall("用户停止守护")
            voice?.endCall()
            publish(running = false)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        when (action) {
            ACTION_PAUSE -> { paused = true; userPaused = true
                // s279手动关双写一致:guard_enabled=false+user_paused_guard=true
                KeepAlive.setEnabled(this, false)
                AppPrefs.setUserPaused(this, true); recorder?.stop()
                WebCapsule.get(this).releasePageMicIfNoCall("用户暂停被动监听")
                RunLog.i("按钮", "你暂停了录音守护，我不会偷偷恢复（已持久化）") }
            ACTION_RESUME -> { userPaused = false; paused = false
                AppPrefs.setUserPaused(this, false)
                KeepAlive.setEnabled(this, true)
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
                // s276:暂停读持久化,守护开关关着不许补启动录音
                userPaused = AppPrefs.userPaused(this)
                paused = userPaused
                if (KeepAlive.isEnabled(this) && !userPaused &&
                    hasRecordPermission() && !FocusNotif.inCallNow) recorder?.start()
                else if (!KeepAlive.isEnabled(this) || userPaused)
                    RunLog.i("系统", "守护开关/暂停闸关着，不补启动录音 | guard=" +
                        KeepAlive.isEnabled(this) + " paused=" + userPaused)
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
    private var assistantObserver: android.database.ContentObserver? = null
    private var reconcileToken: Any? = null
    private var modeListener: android.media.AudioManager.OnModeChangedListener? = null
    private var audioDeviceCallback: android.media.AudioDeviceCallback? = null
    private var scoReceiver: BroadcastReceiver? = null

    /**
     * s252 梯度对账（学 XGoogle scheduleAssistantRoleReconciliation
     * 的行为：旧梯度整组作废，1/5/15/30 秒四档复查；AGPL 只学逻辑）。
     * 事件来源：助理键变化、解锁、守护起来。tick 的 10 秒查保留兜底。
     */
    private fun scheduleAssistantReconcile(why: String) {
        val token = Any(); reconcileToken = token
        handler.removeCallbacksAndMessages(token)
        for (delay in AssistantReclaim.RECONCILE_DELAYS_MS) {
            handler.postDelayed({
                if (reconcileToken === token) reclaimAssistant()
            }, token, delay)
        }
        Log.i(TAG, "assistant reconcile scheduled: " + why)
    }

    /**
     * Maple 会自动抢回默认助理，软重启还会单独把
     * voice_interaction_service 冲回小爱。现在三键都看（识别键
     * 非空指别家才算分叉），只写分叉的键，规矩在
     * [AssistantReclaim]。状态没变就安静；真动手把写前写后记全。
     *
     * s252 亲手改边界：两键整齐改指同一别家且设置页刚在前台，
     * 判用户亲手改，让行 24 小时不抢（持久化，重启不丢）；后台
     * 被抢没有设置页证据，照常梯度写回。让行期内用户在设置里
     * 选回奶龙，对账见 NONE 自动清让行。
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
            val (recognition, rFailed) = read(AssistantReclaim.KEY_RECOGNITION)
            val yieldUntil = AppPrefs.assistantYieldUntil(this)
            val plan = AssistantReclaim.plan(assistant, voice, aFailed || vFailed || rFailed,
                now, assistantLastWriteAt, assistantHoldUntil,
                recognition = recognition, manualYieldUntil = yieldUntil,
                settingsForeground = NailongAccessibilityService
                    .settingsRecentlyForeground(now))
            val state = " | assistant=" + (assistant ?: "空") +
                " voice_interaction_service=" + (voice ?: "空") +
                " voice_recognition_service=" + (recognition ?: "空")
            when (plan.action) {
                AssistantReclaim.Action.NONE -> {
                    assistantLastNote = ""
                    if (yieldUntil > 0) AppPrefs.setAssistantYieldUntil(this, 0L)
                }
                AssistantReclaim.Action.NO_WRITE, AssistantReclaim.Action.WAIT ->
                    note(plan.reason + state)
                AssistantReclaim.Action.YIELD_MANUAL -> {
                    if (now >= yieldUntil) {
                        AppPrefs.setAssistantYieldUntil(this,
                            now + AssistantReclaim.MANUAL_YIELD_MS)
                        note(plan.reason + state +
                            " | 让行已记下，24 小时内不抢；选回奶龙即自动解除")
                    } else note(plan.reason + state)
                }
                AssistantReclaim.Action.HOLD_OFF -> {
                    assistantHoldUntil = now + AssistantReclaim.HOLD_OFF_MS
                    note(plan.reason + state)
                }
                AssistantReclaim.Action.WRITE -> {
                    // 只写分叉的键（学 XGoogle 只写不一致的键）
                    val writes = mutableListOf<String>()
                    if (AssistantReclaim.KEY_ASSISTANT in plan.diverged) writes.add(
                        "assistant=" + Settings.Secure.putString(contentResolver,
                            AssistantReclaim.KEY_ASSISTANT, AssistantReclaim.ME))
                    if (AssistantReclaim.KEY_VOICE in plan.diverged) writes.add(
                        "voice=" + Settings.Secure.putString(contentResolver,
                            AssistantReclaim.KEY_VOICE, AssistantReclaim.ME))
                    val wroteRecognition =
                        AssistantReclaim.KEY_RECOGNITION in plan.diverged
                    if (wroteRecognition) writes.add(
                        "recognition=" + Settings.Secure.putString(contentResolver,
                            AssistantReclaim.KEY_RECOGNITION,
                            AssistantReclaim.ME_RECOGNITION))
                    assistantLastWriteAt = now
                    val (rbA, rbAFailed) = read(AssistantReclaim.KEY_ASSISTANT)
                    val (rbV, rbVFailed) = read(AssistantReclaim.KEY_VOICE)
                    val (rbR, rbRFailed) = read(AssistantReclaim.KEY_RECOGNITION)
                    val accepted = AssistantReclaim.verify(rbA, rbV,
                        rbAFailed || rbVFailed || rbRFailed,
                        recognition = rbR, wroteRecognition = wroteRecognition)
                    val line = plan.reason + " | 写前" + state +
                        " | putString " + writes.joinToString("/") +
                        " | 写后回读 assistant=" + (rbA ?: "空") +
                        " voice_interaction_service=" + (rbV ?: "空") +
                        " voice_recognition_service=" + (rbR ?: "空")
                    if (accepted) {
                        Log.i(TAG, "assistant reclaimed: " + plan.diverged)
                        WakeRouter.repairBinding(this, "守护写回助理键后主动重绑")
                        note(line + " | 系统认了，助理指回奶龙", warn = false)
                    } else {
                        assistantHoldUntil = now + AssistantReclaim.HOLD_OFF_MS
                        note(line + " | 回读不一致，系统没认，我停手十分钟不打架")
                    }
                }
            }
        } catch (e: Exception) { Log.w(TAG, "reclaimAssistant", e) }
    }

    // ---- s252 通话音频保护：卸载-延迟重载-退避，收口一处 ----
    @Volatile private var callAudioInCall = false
    @Volatile private var callAudioYielded = false
    private var callAudioReloadToken: Any? = null
    @Volatile private var callAudioReloadGen = 0

    /** 通话进出边沿（animTick 每 1-3 秒查）：进通话停守护录音让麦，
     *  出通话排延迟恢复。不再靠各处散落发 ACTION_START。 */
    private fun callAudioTransition() {
        val inCall = FocusNotif.inCallNow
        if (inCall == callAudioInCall) return
        callAudioInCall = inCall
        if (inCall) {
            callAudioReloadGen++   // 作废排队中的恢复，别跟通话抢麦
            callAudioReloadToken?.let { handler.removeCallbacksAndMessages(it) }
            if (recorder?.isRunning() == true) {
                recorder?.stop(); callAudioYielded = true
                RunLog.i("通话", "通话开始，守护录音卸载让麦（通话保护）")
            }
        } else {
            RunLog.i("通话", "通话结束，守护录音 " +
                CallAudioGuard.RELOAD_DELAY_MS + "ms 后恢复（通话保护）")
            scheduleCallAudioReload("通话结束", 0)
            // s276:通话结束收尾释放页面麦,防残留通信模式占声道
            handler.postDelayed({
                if (!FocusNotif.inCallNow && !NailongPhase.callIntent)
                    WebCapsule.get(this).releasePageMicIfNoCall("通话结束收尾")
            }, 2_000)
        }
        publish()
    }

    private fun scheduleCallAudioReload(why: String, attempt: Int) {
        val gen = ++callAudioReloadGen
        val token = Any(); callAudioReloadToken = token
        handler.removeCallbacksAndMessages(token)
        val delay = if (attempt <= 0) CallAudioGuard.RELOAD_DELAY_MS
            else CallAudioGuard.retryDelayMs(attempt - 1)
        handler.postDelayed({
            if (gen != callAudioReloadGen) return@postDelayed   // 过期恢复作废
            val otherRec = try {
                (getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager)
                    .activeRecordingConfigurations.any {
                        recUid(it) != android.os.Process.myUid() }
            } catch (e: Exception) { false }
            val (verdict, reason) = CallAudioGuard.reloadVerdict(attempt,
                inCall = FocusNotif.inCallNow, callIntent = NailongPhase.callIntent,
                userPaused = userPaused || paused || !KeepAlive.isEnabled(this),
                hasPermission = hasRecordPermission(),
                imeUp = ImeWatch.anyImeWindow, otherRecording = otherRec)
            when (verdict) {
                CallAudioGuard.ReloadVerdict.RELOAD -> {
                    recorder?.start(); callAudioYielded = false
                    RunLog.i("通话", "守护录音已恢复（" + why + "）| " + reason)
                    publish()
                }
                CallAudioGuard.ReloadVerdict.RETRY -> {
                    RunLog.i("通话", "守护录音恢复推迟（" + why + "）| " + reason)
                    scheduleCallAudioReload(why, attempt + 1)
                }
                CallAudioGuard.ReloadVerdict.GIVE_UP ->
                    RunLog.i("通话", "守护录音本轮不恢复（" + why + "）| " + reason)
            }
        }, token, delay)
    }

    /** 状态 tick 兜底对账：不在通话、没暂停、有权限、输入法不在、
     *  别人没在录、守护录音却没跑——补启动。漏发恢复发送不再假死。 */
    private fun callAudioReconcile() {
        WebCapsule.get(this).checkIdleAudioMode()   // s276 模式看门狗兜底
        if (FocusNotif.inCallNow || NailongPhase.callIntent) return
        // s276:guard_enabled=false/持久暂停时补启动绝不拉起录音
        if (!KeepAlive.isEnabled(this) || AppPrefs.userPaused(this)) return
        if (userPaused || paused || !hasRecordPermission()) return
        if (recorder?.isRunning() == true) return
        if (ImeWatch.anyImeWindow) return
        val otherRec = try {
            (getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager)
                .activeRecordingConfigurations.any {
                    recUid(it) != android.os.Process.myUid() }
        } catch (e: Exception) { false }
        if (otherRec) return
        recorder?.start(); callAudioYielded = false
        RunLog.i("通话", "状态对账：守护录音该录没录，已补启动")
        publish()
    }

    fun statusLine(): String = publish().line()

    /** 把当前实情整份发出去。动作处理完、状态 tick、销毁都调，不靠谁记得。 */
    private fun publish(running: Boolean = true): GuardSnapshot {
        // s252 recording 认真持麦，不认 running 旗（让麦等待不假活）
        val snap = GuardSnapshot(running, paused, recorder?.isHoldingMic() == true,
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
        try { assistantObserver?.let { contentResolver.unregisterContentObserver(it) } }
        catch (ignored: Exception) {}
        try { scoReceiver?.let { unregisterReceiver(it) } } catch (ignored: Exception) {}
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
            if (Build.VERSION.SDK_INT >= 31) modeListener?.let {
                am.removeOnModeChangedListener(it) }
            audioDeviceCallback?.let { am.unregisterAudioDeviceCallback(it) }
        } catch (ignored: Exception) {}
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
