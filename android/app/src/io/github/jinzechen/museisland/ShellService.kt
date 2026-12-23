package io.github.jinzechen.museisland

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
        paused -> "守护中，录音关着"
        !hasPermission -> "等待录音权限"
        inCall && !recording -> "通话中，录音让了麦"
        recording -> "守护中，录音开着"
        recordError -> "录音出错"
        else -> "守护中"
    }
}

object GuardState {
    @Volatile var snapshot: GuardSnapshot? = null
}

/** 无界面守护前台服务：灵动岛状态 + 网页壳 + 语音通话入口，持续录音是默认关的可选项。保活见 KeepAlive。 */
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
            IslandState.refreshFrame(this@ShellService)
            callAudioTransition()   // 通话进出统一状态机，1 秒内发现
            publish()   // 主页的录音格靠这份快照，通话占麦要几秒内看得出来
            // 帧/文字本来事件推送(postOfficial/postCallFrame->listener),动画drawable自己走RenderThread;
            // 这个tick只是兜底,300ms常刷纯唤醒主线程。通话1s/空闲3s,看得见的帧率不变。
            handler.postDelayed(this, if (IslandState.inCallNow) 1000 else 3000)
        }
    }
    private val statusTick = object : Runnable {
        override fun run() {
            writeStatus()
            reclaimAssistant()       // 助理三键对账（未启用时静默，见启用闸）
            callAudioReconcile()     // 兜底对账：该录没录就补，不靠散落发送
            SelfHeal.ensureAll(this@ShellService, "状态tick") // s136岛自愈对账
            Uploader.purgeOld(this@ShellService, 55_000, recorder?.currentSegment ?: "")
            handler.postDelayed(this, 10_000)
        }
    }

    override fun onCreate() {
        super.onCreate() // App 不带 TTS 合成，走系统 TTS
        RunLog.init(this)   // 幂等：Application 已经起过，这里是保险
        RunLog.i("系统", "守护服务起来了，常驻网页壳跟着起；录音看你的开关，默认关")
        IslandState.callPriority = false
        voice = VoiceSession(this)
        WebCapsule.get(this).start() // 内置网页壳：官网胶囊实时同步主线
        SelfHeal.ensureAll(this, "守护起来") // s136被拉回来先补岛
        recorder = Recorder(this, object : Recorder.WakeListener {
            override fun onWakeCandidate() { Log.i(TAG, "wake candidate (energy)") }
            override fun onVoice() {
                heardVoiceAt = System.currentTimeMillis()
                Log.i(TAG, "听到你说话了")
            }
        })
        // 键盘起来就让麦（上游 v40）：输入法语音输入和持续录音抢同一
        // 支麦，键盘里语音输入不了。键盘落下再恢复——但持续录音默认
        // 关，只有使用者亲手开过（recordingEnabled）才续上，暂停/通话
        // 的闸同样不破，绝不借键盘落下偷偷开录音。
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
                        if (!userPaused && AppConfig.recordingEnabled(this) && hasRecordPermission() && !IslandState.inCallNow) {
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
                                .cancel(IslandState.NOTIF_ID) } catch (ignored: Exception) {}
                        }
                        Intent.ACTION_SCREEN_ON ->
                            IslandGate.setLockHidden(LockGate.isKeyguardShowing(this@ShellService), "SCREEN_ON")
                        Intent.ACTION_USER_PRESENT -> {
                            IslandGate.setLockHidden(false, "USER_PRESENT")
                            RunLog.i("锁屏", "解锁了,岛恢复,队列接着发")
                            SendQueue.kick("user-present")
                            scheduleAssistantReconcile("解锁")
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
        // 助理对账事件触发：三键任一变化就排梯度复查（我们自己写回
        // 也会触发，梯度里 plan=NONE 就安静，不打架）。解锁/守护
        // 起来同样排梯度。没启用过对账时 reclaimAssistant 静默返回，
        // 只有亲眼见三键指自己才启用——默认不抢任何人的助理位。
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
        // 通话音频路由信号：模式/SCO/设备变化只记日志并重置恢复
        // 计时，绝不直接抢麦。持续录音没开（公开版默认）时连日志
        // 都不记，不刷屏。
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
            if (Build.VERSION.SDK_INT >= 31) {
                val l = android.media.AudioManager.OnModeChangedListener { mode ->
                    if (callAudioYielded || AppConfig.recordingEnabled(this)) {
                        RunLog.i("通话", "音频模式变了 mode=" + mode +
                            " 通话=" + IslandState.inCallNow + "，恢复计时重置")
                        if (!IslandState.inCallNow) scheduleCallAudioReload("音频模式变化", 0)
                    }
                }
                modeListener = l; am.addOnModeChangedListener(mainExecutor, l)
            }
            val devCb = object : android.media.AudioDeviceCallback() {
                override fun onAudioDevicesAdded(added: Array<out android.media.AudioDeviceInfo>?) {
                    if (callAudioYielded || AppConfig.recordingEnabled(this@ShellService)) {
                        RunLog.i("通话", "音频设备接入 " + (added?.size ?: 0) +
                            " 个，通话=" + IslandState.inCallNow + "，不抢麦")
                        if (!IslandState.inCallNow) scheduleCallAudioReload("音频设备接入", 0)
                    }
                }
                override fun onAudioDevicesRemoved(removed: Array<out android.media.AudioDeviceInfo>?) {
                    if (callAudioYielded || AppConfig.recordingEnabled(this@ShellService)) {
                        RunLog.i("通话", "音频设备拔出 " + (removed?.size ?: 0) +
                            " 个，通话=" + IslandState.inCallNow + "，不抢麦")
                        if (!IslandState.inCallNow) scheduleCallAudioReload("音频设备拔出", 0)
                    }
                }
            }
            audioDeviceCallback = devCb; am.registerAudioDeviceCallback(devCb, handler)
            val scoRecv = object : BroadcastReceiver() {
                override fun onReceive(c: Context?, i: Intent?) {
                    if (!callAudioYielded && !AppConfig.recordingEnabled(this@ShellService)) return
                    val state = i?.getIntExtra(
                        android.media.AudioManager.EXTRA_SCO_AUDIO_STATE, -1)
                    RunLog.i("通话", "蓝牙 SCO 状态=" + state +
                        " 通话=" + IslandState.inCallNow + "，不抢麦")
                    if (!IslandState.inCallNow) scheduleCallAudioReload("蓝牙SCO变化", 0)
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
            recorder?.stop()
            voice?.endCall()
            publish(running = false)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        when (action) {
            ACTION_PAUSE -> { paused = true; userPaused = true
                AppConfig.setRecordingEnabled(this, false); recorder?.stop()
                RunLog.i("按钮", "你关了持续录音，我不会偷偷恢复") }
            ACTION_RESUME -> { userPaused = false; paused = false
                AppConfig.setRecordingEnabled(this, true)
                RunLog.i("按钮", "你亲手打开了持续录音")
                if (hasRecordPermission() && !IslandState.inCallNow) recorder?.start() }
            ACTION_MIC_OFF -> { recorder?.stop(); RunLog.i("系统", "麦克风让出去了，守护录音先停") }
            ACTION_SCAN -> {
                Log.i(TAG, "scan window button pressed"); VoiceSession.wake()
                val result = IslandAccessibilityService.scanNow(this)
                IslandState.postStatusForce(this, "说话中", result)
                voice?.speak(result)
            }
            ACTION_WAKE -> {
              if (LockGate.blocked(this, "ACTION_WAKE")) {
                // 锁屏不进会话、不拨通话、不停守护录音去开麦；通话中锁屏也不强挂
              } else {
                RunLog.i("唤醒", "收到唤醒（电源键/岛），我停守护录音、把长按页拉起来" +
                    " | 通话中=" + IslandState.inCallNow)
                recorder?.stop()
                // 不在这里点电话:会话onShow点一次,双点会取消连接中通话致失败
                IslandState.callPriority = true
                IslandState.callPriorityAt = System.currentTimeMillis()
                IslandState.postStatus(this, "听你说话", "助手在，听你说。", true)
                WakeRouter.wake(this, "电源键/岛") // s148:失败修复重试+兜底,绝不擅自拨号
              }
            }
            else -> {
                // 持续录音默认关:守护起来、开机、看门狗拉起都不许顺手开录音,
                // 只有使用者在 App 里打开过(recording_enabled)才续上。
                // 通话中重启也不抢麦，通话结束的 ACTION_START 会再来
                paused = !AppConfig.recordingEnabled(this) || userPaused
                if (!paused && hasRecordPermission() && !IslandState.inCallNow) recorder?.start()
            }
        }
        // 只留圆形自绘岛：前台服务用普通通知，旧超级岛通知取消掉
        try {
            getSystemService(android.app.NotificationManager::class.java)
                .cancel(IslandState.NOTIF_ID)
        } catch (ignored: Exception) {}
        val notif = IslandState.buildPlain(this)
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(IslandState.FGS_ID, notif,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(IslandState.FGS_ID, notif)
            }
        } catch (e: Exception) {
            Log.w(TAG, "FGS fallback", e)
            startForeground(IslandState.FGS_ID, notif)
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


    // ---- 助理角色对账：三键梯度、亲手改让行、只写分叉键 ----
    @Volatile private var assistantLastWriteAt = 0L
    @Volatile private var assistantHoldUntil = 0L
    @Volatile private var assistantLastNote = ""
    private var assistantObserver: android.database.ContentObserver? = null
    private var reconcileToken: Any? = null
    private var modeListener: android.media.AudioManager.OnModeChangedListener? = null
    private var audioDeviceCallback: android.media.AudioDeviceCallback? = null
    private var scoReceiver: BroadcastReceiver? = null

    /**
     * 梯度对账：旧梯度整组作废，1/5/15/30 秒四档复查。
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
     * 三键都看（识别键非空指别家才算分叉），只写分叉的键，规矩在
     * [AssistantReclaim]。状态没变就安静；真动手把写前写后记全。
     *
     * 公开版启用闸：使用者没把本应用选成默认助理之前不进对账——
     * 亲眼见三键指自己才记启用（AppPrefs.assistantGuardEnabled），
     * 没启用且分叉就静默返回，不强抢、不刷屏。启用后亲手改的
     * 边界：两键整齐改指同一别家且设置页刚在前台，判亲手改，
     * 让行 24 小时不抢（持久化，重启不丢）；后台被抢没有设置页
     * 证据，照常梯度写回。让行期内在设置里选回本应用，对账见
     * NONE 自动清让行。没 WRITE_SECURE_SETTINGS 授权（adb
     * pm grant 才能给）时不试写、只记一句，不跟系统打架。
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
                settingsForeground = IslandAccessibilityService
                    .settingsRecentlyForeground(now))
            val state = " | assistant=" + (assistant ?: "空") +
                " voice_interaction_service=" + (voice ?: "空") +
                " voice_recognition_service=" + (recognition ?: "空")
            if (plan.action == AssistantReclaim.Action.NONE) {
                assistantLastNote = ""
                if (yieldUntil > 0) AppPrefs.setAssistantYieldUntil(this, 0L)
                if (!AppPrefs.assistantGuardEnabled(this)) {
                    AppPrefs.setAssistantGuardEnabled(this, true)
                    RunLog.i("系统", "三键都指本应用，助理对账启用：以后被系统冲走会梯度写回，" +
                        "亲手在设置里换别家会让行 24 小时不抢")
                }
                return
            }
            // 没启用过 = 使用者还没选本应用当默认助理：静默，不抢不刷屏
            if (!AppPrefs.assistantGuardEnabled(this)) return
            when (plan.action) {
                AssistantReclaim.Action.NONE -> Unit // 上面已处理
                AssistantReclaim.Action.NO_WRITE, AssistantReclaim.Action.WAIT ->
                    note(plan.reason + state)
                AssistantReclaim.Action.YIELD_MANUAL -> {
                    if (now >= yieldUntil) {
                        AppPrefs.setAssistantYieldUntil(this,
                            now + AssistantReclaim.MANUAL_YIELD_MS)
                        note(plan.reason + state +
                            " | 让行已记下，24 小时内不抢；选回本应用即自动解除")
                    } else note(plan.reason + state)
                }
                AssistantReclaim.Action.HOLD_OFF -> {
                    assistantHoldUntil = now + AssistantReclaim.HOLD_OFF_MS
                    note(plan.reason + state)
                }
                AssistantReclaim.Action.WRITE -> {
                    if (checkSelfPermission(
                            android.Manifest.permission.WRITE_SECURE_SETTINGS) !=
                            PackageManager.PERMISSION_GRANTED) {
                        note(plan.reason + state +
                            " | 但没写安全设置的授权，我不试写也不打架；" +
                            "去设置里把默认助理选回本应用，或 adb pm grant 授权后我自动写回")
                        return
                    }
                    // 只写分叉的键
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
                        note(line + " | 系统认了，助理指回本应用", warn = false)
                    } else {
                        assistantHoldUntil = now + AssistantReclaim.HOLD_OFF_MS
                        note(line + " | 回读不一致，系统没认，我停手十分钟不打架")
                    }
                }
            }
        } catch (e: Exception) { Log.w(TAG, "reclaimAssistant", e) }
    }

    // ---- 通话音频保护：卸载-延迟重载-退避，收口一处 ----
    @Volatile private var callAudioInCall = false
    @Volatile private var callAudioYielded = false
    private var callAudioReloadToken: Any? = null
    @Volatile private var callAudioReloadGen = 0

    /** 通话进出边沿（animTick 每 1-3 秒查）：进通话停守护录音让麦，
     *  出通话排延迟恢复。持续录音没开时不排恢复、不记日志。 */
    private fun callAudioTransition() {
        val inCall = IslandState.inCallNow
        if (inCall == callAudioInCall) return
        callAudioInCall = inCall
        if (inCall) {
            callAudioReloadGen++   // 作废排队中的恢复，别跟通话抢麦
            callAudioReloadToken?.let { handler.removeCallbacksAndMessages(it) }
            if (recorder?.isRunning() == true) {
                recorder?.stop(); callAudioYielded = true
                RunLog.i("通话", "通话开始，守护录音卸载让麦（通话保护）")
            }
        } else if (callAudioYielded || AppConfig.recordingEnabled(this)) {
            RunLog.i("通话", "通话结束，守护录音 " +
                CallAudioGuard.RELOAD_DELAY_MS + "ms 后恢复（通话保护）")
            scheduleCallAudioReload("通话结束", 0)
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
                inCall = IslandState.inCallNow, callIntent = IslandPhase.callIntent,
                // 公开版持续录音默认关：没亲手开过就当暂停，绝不借恢复偷开
                userPaused = userPaused || !AppConfig.recordingEnabled(this),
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

    /** 状态 tick 兜底对账：不在通话、录音开着、没暂停、有权限、
     *  输入法不在、别人没在录、守护录音却没跑——补启动。 */
    private fun callAudioReconcile() {
        if (IslandState.inCallNow || IslandPhase.callIntent) return
        if (userPaused || !AppConfig.recordingEnabled(this) || !hasRecordPermission()) return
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
        // recording 认真持麦，不认 running 旗（让麦等待不假活）
        val snap = GuardSnapshot(running, paused, recorder?.isHoldingMic() == true,
            recorder?.lastError == true, hasRecordPermission(),
            IslandState.inCallNow, System.currentTimeMillis())
        GuardState.snapshot = snap
        return snap
    }

    private fun writeStatus() {
        try {
            val f = File(filesDir, "status.txt")
            FileWriter(f).use { w ->
                w.write("state=" + statusLine() + "\n")
                w.write("recording=" + (recorder?.isHoldingMic() == true) + "\n")
                w.write("bytes=" + (recorder?.bytesWritten ?: 0) + "\n")
                w.write("segment=" + (recorder?.currentSegment ?: "") + "\n")
                w.write("voice=" + voice?.state() + "\n")
                w.write("heardVoiceAt=" + heardVoiceAt + "\n")
                // 听到的原话不落盘（）：status.txt 只留长度，
                // 主界面本来也只读 state= 那一行
                w.write("lastHeardLen=" + (voice?.lastHeard?.length ?: 0) + "\n")
                w.write("time=" + System.currentTimeMillis() + "\n")
            }
        } catch (e: Exception) {
            Log.w(TAG, "writeStatus", e)
        }
    }

    /** 划掉最近任务(用户:后台关了你也跟着关)。stopWithTask
     *  已明写 false、前台服务+START_STICKY 原本就有,HyperOS 照杀进程的
     *  话这句是最后遗言:记日志、排 1.5 秒闹钟拉回来,不 stopSelf。 */
    override fun onTaskRemoved(rootIntent: Intent?) {
        RunLog.w("系统", "你把助手从最近任务划掉了,守护不该跟着关 | 守护开关=" +
            KeepAlive.isEnabled(this) + " 通话=" + IslandState.inCallNow)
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
        private const val TAG = "IslandShell"
        const val ACTION_START = "io.github.jinzechen.museisland.START"
        const val ACTION_PAUSE = "io.github.jinzechen.museisland.PAUSE"
        const val ACTION_WAKE = "io.github.jinzechen.museisland.WAKE"
        const val ACTION_STOP = "io.github.jinzechen.museisland.STOP"
        const val ACTION_SCAN = "io.github.jinzechen.museisland.SCAN"
        const val ACTION_MIC_OFF = "io.github.jinzechen.museisland.MIC_OFF"
        const val ACTION_RESUME = "io.github.jinzechen.museisland.RESUME"
        @Volatile var userPaused = false
    }
}
