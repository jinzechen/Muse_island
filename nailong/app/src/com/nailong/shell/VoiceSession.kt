package com.nailong.shell

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.util.Log
import java.util.ArrayList
import java.util.Locale

/**
 * 唤醒后语音对话最小闭环：系统 SpeechRecognizer 听中文 -> 显示/日志 ->
 * TTS 朗读回复。当前回复为本地规则（确认听到了什么），
 * 云端奶龙大脑通道为里程碑3，未接，不假装。
 *
 * 0.5.0 第 1 段的红线：官网通话在进行时，这一套本地听说整体禁掉。
 * ensureSpeakerMedia 会切模式、抢音频焦点、抬音量，SpeechRecognizer
 * 会跟 WebRTC 抢麦——通话中打开主页、点进旧通话页、来一条推送播报，
 * 都不许把 Chromium 的音频会话顶进坏状态。播报的文字照旧上岛和进
 * 日志，只是通话中不出本地声音。
 */
class VoiceSession(context: Context) {
    enum class State { IDLE, LISTENING, THINKING, PLAYING }

    fun interface Ui {
        fun onText(heard: String?, reply: String?)
    }

    private val ctx: Context = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null
    private var recognizer: SpeechRecognizer? = null

    @Volatile
    private var stateField: State = State.IDLE

    @JvmField
    @Volatile
    var lastHeard: String = ""

    fun state(): State {
        return stateField
    }

    fun setUi(ui: Ui?) {
        VoiceSession.ui = ui
    }

    @Volatile
    private var listenAfterSpeak: Boolean = false
    private var errStreak: Int = 0

    @Synchronized
    fun startCall(trigger: String) {
        if (FocusNotif.inCallNow) {
            RunLog.i("通话", "官网通话在进行，本地语音页不另起一套听说（" + trigger + "）")
            return
        }
        FocusNotif.callPriority = true; FocusNotif.callPriorityAt = System.currentTimeMillis() // 长按通话中才允许通话状态临时优先于官网
        // 只有明确唤醒（长按/点通话/点分析）才进通话；已在通话中不重复打招呼
        if (awake() && stateField != State.IDLE) {
            // 已在通话：给即时反馈并重新开听，绝不点了没反应
            Log.i(TAG, "startCall again " + trigger)
            ui?.onText("", "奶龙在听…")
            FocusNotif.postStatus(ctx, "听你说话", "奶龙在，听你说。")
            if (!speaking) { stateField = State.LISTENING; listenAfterSpeak = true; listenOnce() }
            return
        }
        wake(); errStreak = 0
        Log.i(TAG, "voice call start trigger=" + trigger); FocusNotif.postStatus(ctx, "听你说话", "奶龙在，听你说。")
        stateField = State.LISTENING
        listenAfterSpeak = true
        // 不播问候语（23:30 用户去掉），直接听
    }

    fun listenOnce() {
        if (FocusNotif.inCallNow) {
            // 识别器开麦会跟 WebRTC 抢同一支话筒，通话中直接不听
            Log.i(TAG, "listen blocked, web call in progress"); return
        }
        if (!awake()) { Log.i(TAG, "listen blocked, asleep"); return }
        if (speaking) { main.postDelayed({ listenOnce() }, 600); return }
        val since = System.currentTimeMillis() - speakDoneAt
        if (since < 1200) { main.postDelayed({ listenOnce() }, 1200 - since); return }
        main.post {
            try {
                if (!SpeechRecognizer.isRecognitionAvailable(ctx)) {
                    Log.e(TAG, "no speech recognition service")
                    ui?.onText("", "这台手机没有可用的语音识别服务")
                    return@post
                }
                if (recognizer == null) {
                    recognizer = SpeechRecognizer.createSpeechRecognizer(ctx)
                    recognizer!!.setRecognitionListener(object : RecognitionListener {
                        override fun onReadyForSpeech(p: Bundle?) { Log.i(TAG, "ready for speech") }
                        override fun onBeginningOfSpeech() { Log.i(TAG, "beginning of speech") }
                        override fun onRmsChanged(v: Float) {
                            rms = Math.max(0f, Math.min(1f, (v + 2f) / 12f))
                        }
                        override fun onBufferReceived(b: ByteArray?) {}
                        override fun onEndOfSpeech() { Log.i(TAG, "end of speech") }
                        override fun onError(e: Int) {
                            // 没人说话就安静睡回去，绝不无限重试/自言自语
                            Log.e(TAG, "recognizer error=" + e); try { recognizer!!.destroy() } catch (ignored: Exception) {}; recognizer = null
                            errStreak++
                            if (errStreak >= 2 || !awake()) { sleep("no-speech"); return }
                            stateField = State.LISTENING
                            main.postDelayed({ listenOnce() }, 1500)
                        }
                        override fun onResults(r: Bundle?) {
                            if (speaking || System.currentTimeMillis() - speakDoneAt < 1200) {
                                Log.i(TAG, "result ignored (own voice echo window)"); return
                            }
                            val list: ArrayList<String>? = r!!.getStringArrayList(
                                    SpeechRecognizer.RESULTS_RECOGNITION)
                            val heard = if (list != null && list.isNotEmpty()) list[0] else ""
                            if (isEcho(heard)) {
                                Log.i(TAG, "echo dropped (own voice) len=" + heard.length)
                                main.postDelayed({ listenOnce() }, 600)
                                return
                            }
                            onHeard(heard)
                        }
                        override fun onPartialResults(r: Bundle?) {
                            if (speaking || System.currentTimeMillis() - speakDoneAt < 1200) return
                            val list: ArrayList<String>? = r!!.getStringArrayList(
                                    SpeechRecognizer.RESULTS_RECOGNITION)
                            if (list != null && list.isNotEmpty() && ui != null)
                                ui!!.onText(list[0], "奶龙在听…")
                            FocusNotif.postStatus(ctx, "听你说话", "你说：" + list!![0])
                        }
                        override fun onEvent(t: Int, p: Bundle?) {}
                    })
                }
                val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                        RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                i.putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN")
                i.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                i.putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, ctx.packageName)
                stateField = State.LISTENING
                recognizer!!.startListening(i)
                Log.i(TAG, "listening zh-CN")
            } catch (e: Exception) {
                Log.e(TAG, "listen failed", e)
                ui?.onText("", "听筒启动失败：" + e.message)
            }
        }
    }

    @Synchronized
    fun sleep(why: String) {
        awakeUntil = 0; stateField = State.IDLE; errStreak = 0
        if (!speaking) listenAfterSpeak = false // 播报进行中不掐 speaking，防回调/看门狗错乱
        Log.i(TAG, "voice sleep " + why + " (silent until woken)")
        FocusNotif.restoreOfficial(ctx) // 通话结束立即恢复官网状态
        main.post { if (recognizer != null) { try { recognizer!!.cancel() } catch (ignored: Exception) {} } }
    }

    /** 文字输入/建议chip：和语音同一条路（同步Muse映射+朗读回复）。 */
    fun submitText(text: String?) {
        if (text == null || text.trim().isEmpty()) return
        FocusNotif.callPriority = true; FocusNotif.callPriorityAt = System.currentTimeMillis()
        wake()
        main.post { if (recognizer != null) {
            try { recognizer!!.cancel() } catch (ignored: Exception) {} } }
        Log.i(TAG, "submitText len=" + text.trim().length)
        onHeard(text.trim())
    }

    private fun onHeard(heard: String?) {
        if (!awake()) { Log.w(TAG, "heard while asleep, ignored len=" + (heard?.length ?: 0)); return }
        if (heard == null || heard.trim().isEmpty()) {
            // 没听清绝不回话（旧版"没听清再说一遍"会自己循环叫）
            errStreak++
            if (errStreak >= 2) sleep("empty-heard") else main.postDelayed({ listenOnce() }, 1200)
            return
        }
        if (System.currentTimeMillis() - speakDoneAt < 4000 && isEcho(heard)) {
            Log.i(TAG, "echo dropped in onHeard len=" + heard.length); return
        }
        wake(); errStreak = 0
        lastHeard = heard
        stateField = State.THINKING; FocusNotif.postStatus(ctx, "思考中", "你说：" + heard)
        Log.i(TAG, "heard len=" + heard.length)
        // 对话映射到Muse：同步服务器邮箱，等Muse回复下发；超时本地兜底
        ui?.onText(heard, "奶龙在想…")
        // 不再25秒超时丢回复：常驻轮询补收，思考中一直等真回复
        ChatSync.sendOnly(ctx, heard, object : ChatSync.Cb {
            override fun onReply(reply: String) {}
            override fun onTimeout() { main.post { deliver(heard, "奶龙没连上Muse，你检查一下网络再说一遍。") } }
        })
    }

    /** Muse主动回复/进度播报：用户明确要求真实外放+显示，绝不因未唤醒只上岛不说话
     *  （真因21:51 id=100：push reply收到后 reply while asleep, island only）。 */
    fun deliverPush(reply: String) {
        main.post {
            val wasAwake = awake()
            wake()
            Log.i(TAG, "push reply broadcast speak wasAwake=" + wasAwake + " len=" + reply.length)
            deliver(lastHeard, reply, true, wasAwake)
        }
    }

    fun applyStatus(text: String) {
        main.post {
            if (FocusNotif.hasOfficial()) {
                Log.i(TAG, "parent status ignored, official a11y sync active len=" + text.length)
                return@post // 官网直读为准，猜的状态不覆盖
            }
            val a = text.split(Regex("\\|"), 2)
            FocusNotif.postStatusForce(ctx, a[0], if (a.size > 1) a[1] else a[0])
            ui?.onText(lastHeard, if (a.size > 1) a[1] else a[0])
        }
    }

    private fun deliver(heard: String?, reply: String) { deliver(heard, reply, false, true) }

    private fun deliver(heard: String?, reply: String, broadcast: Boolean, listenAfter: Boolean) {
        if (!broadcast && !awake()) { Log.w(TAG, "reply while asleep, island only len=" + reply.length)
            FocusNotif.postStatus(ctx, "奶龙", reply); return }
        if (broadcast) wake()
        ui?.onText(heard, reply)
        stateField = State.PLAYING; FocusNotif.postStatus(ctx, "说话中", reply)
        listenAfterSpeak = listenAfter
        speak(reply, broadcast)
    }

    @Synchronized
    fun endCall() {
        FocusNotif.restoreOfficial(ctx)
        stateField = State.IDLE; speaking = false; speakDoneAt = System.currentTimeMillis()
        listenAfterSpeak = false
        main.post { if (recognizer != null) { try { recognizer!!.cancel() } catch (ignored: Exception) {} } }
        tts?.stop()
    }

    /** 麦克风按钮：没在听就开听，在听就重开（即时反馈）。 */
    @Synchronized
    fun micTap() {
        if (FocusNotif.inCallNow) return
        FocusNotif.callPriority = true; FocusNotif.callPriorityAt = System.currentTimeMillis()
        wake()
        if (speaking) { ui?.onText("", "奶龙在想…"); return }
        stateField = State.LISTENING; errStreak = 0
        FocusNotif.postStatus(ctx, "听你说话", "奶龙在，听你说。")
        ui?.onText("", "奶龙在听…")
        main.post { if (recognizer != null) { try { recognizer!!.cancel() } catch (ignored: Exception) {} } }
        main.postDelayed({ listenOnce() }, 250)
    }

    @Volatile
    private var ttsReady: Boolean = false
    private var pendingSpeak: String? = null

    @Synchronized
    fun speak(text: String) { speak(text, false) }

    @Synchronized
    fun speak(text: String, force: Boolean) {
        if (FocusNotif.inCallNow) {
            // 本地 TTS 要切模式抢焦点，通话中不出声；文字已经上岛了，
            // 这里只记下没播，不排队补播（挂断后突然冒出一句旧播报更吓人）
            RunLog.i("通话", "通话中压下一条本地播报，不抢音频焦点 | 长=" + text.length)
            listenAfterSpeak = false
            return
        }
        if (force) wake()
        if (!awake()) { Log.w(TAG, "speak blocked, not woken len=" + text.length); return }
        speaking = true; speakStartAt = System.currentTimeMillis(); lastSpoken = text
        main.post { if (recognizer != null) { try { recognizer!!.cancel(); recognizer!!.destroy() } catch (ignored: Exception) {}; recognizer = null } }
        Log.i(TAG, "speak request (mic muted, half-duplex) len=" + text.length)
        // 兜底：播放回调丢了也不能永久哑/聋；只认本轮speak，旧看门狗不得误杀新播报
        val myStart = speakStartAt
        main.postDelayed({ if (speaking && speakStartAt == myStart) finishSpeak("watchdog") },
                6000 + text.length * 450L)
        ensureSpeakerMedia()
        // 奶龙App不带合成(2026-12-21用户定:App与独立奶龙TTS两条线)。
        // 只走系统TextToSpeech:装了独立奶龙TTS就选它,没装回退系统默认。
        main.post {
            synchronized(this@VoiceSession) {
                if (tts == null || !ttsReady) {
                    pendingSpeak = text
                    if (tts == null) initTts()
                } else doSpeak(text)
            }
        }
    }

    @Synchronized
    private fun finishSpeak(why: String) {
        if (!speaking) return
        speaking = false; speakDoneAt = System.currentTimeMillis()
        try { val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
              if (focusReq != null) am.abandonAudioFocusRequest(focusReq!!) } catch (ignored: Exception) {}
        Log.i(TAG, "speak done " + why + ", mic reopens in 1200ms")
        if (listenAfterSpeak && awake()) {
            listenAfterSpeak = false; stateField = State.LISTENING
            FocusNotif.postStatus(ctx, "听你说话", "奶龙在，听你说。")
            main.postDelayed({ listenOnce() }, 1200)
        } else { listenAfterSpeak = false; stateField = State.IDLE
            // 播报完恢复官网真实状态，不被本地听你说话覆盖（真同步）
            FocusNotif.restoreOfficial(ctx) }
    }

    private var ttsNailongFailed = false
    private fun initTts() {
        val engine = if (!ttsNailongFailed && engineInstalled(NAILONG_TTS_ENGINE)) NAILONG_TTS_ENGINE else null
        Log.i(TAG, "tts engine=" + (engine ?: "system-default"))
        val listener = TextToSpeech.OnInitListener { status ->
            Log.i(TAG, "tts init status=" + status
                    + " engine=" + (if (tts == null) "null" else tts!!.defaultEngine))
            if (status == TextToSpeech.SUCCESS) {
                val lang = tts!!.setLanguage(Locale.CHINA)
                Log.i(TAG, "tts setLanguage zh result=" + lang)
                tts!!.setAudioAttributes(AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA) // s113与STREAM_MUSIC对齐
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                tts!!.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(id: String?) { Log.i(TAG, "tts onStart " + id) }
                    override fun onDone(id: String?) { Log.i(TAG, "tts onDone " + id)
                        try { val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                              if (focusReq != null) am.abandonAudioFocusRequest(focusReq!!) } catch (ignored: Exception) {}
                        finishSpeak("tts") }
                    override fun onError(id: String?) { Log.e(TAG, "tts onError " + id); finishSpeak("tts-error") }
                    override fun onError(id: String?, code: Int) {
                        Log.e(TAG, "tts onError " + id + " code=" + code); finishSpeak("tts-error") }
                })
                ttsReady = true
                val pending = pendingSpeak; pendingSpeak = null
                if (pending != null) doSpeak(pending)
            } else {
                Log.e(TAG, "tts init failed, will retry on next speak")
                try { tts!!.shutdown() } catch (ignored: Exception) {}
                tts = null; ttsReady = false
                if (engine != null) { ttsNailongFailed = true
                    // 独立引擎装了但起不来:回退系统默认,pending还在就继续说
                    Log.w(TAG, "nailong tts failed, fallback system default")
                    if (pendingSpeak != null) main.post { if (tts == null) initTts() } }
            }
        }
        tts = if (engine != null) TextToSpeech(ctx, listener, engine) else TextToSpeech(ctx, listener)
    }

    private fun engineInstalled(pkg: String): Boolean = try {
        ctx.packageManager.getPackageInfo(pkg, 0); true
    } catch (e: Exception) { false }

    private var focusReq: AudioFocusRequest? = null

    private fun ensureSpeakerMedia() {
        if (FocusNotif.inCallNow) return   // 最后一道闸：通话中谁调进来都不碰模式和焦点
        try {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA) // s113与STREAM_MUSIC对齐
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
            focusReq?.let { try { am.abandonAudioFocusRequest(it) } catch (ignored: Exception) {} }
            focusReq = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                    .setAudioAttributes(attrs).setWillPauseWhenDucked(false).build()
            val fr = am.requestAudioFocus(focusReq!!)
            Log.i(TAG, "speaker-media musicVol=" + am.getStreamVolume(AudioManager.STREAM_MUSIC)
                    + "/" + am.getStreamMaxVolume(AudioManager.STREAM_MUSIC) + " assistantVol=" + am.getStreamVolume(11)
                    + " mode=" + am.mode + " speakerOn=" + am.isSpeakerphoneOn
                    + " focus=" + fr + " btSco=" + am.isBluetoothScoOn
                    + " wired=" + am.isWiredHeadsetOn)
        } catch (e: Exception) { Log.e(TAG, "ensureSpeakerMedia", e) }
    }

    private fun doSpeak(text: String) {
        ensureSpeakerMedia()
        val params = Bundle()
        params.putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f)
        params.putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_MUSIC)
        val r = tts!!.speak(text, TextToSpeech.QUEUE_FLUSH, params, "nailong")
        Log.i(TAG, "tts speak result=" + r + " len=" + text.length)
        if (r == TextToSpeech.ERROR) {
            // not bound to TTS engine 等情况：重建引擎并重播一次
            ttsReady = false
            try { tts!!.shutdown() } catch (ignored: Exception) {}
            tts = null; pendingSpeak = text; initTts()
        }
    }

    companion object {
        private const val TAG = "NailongVoice"
        // 独立奶龙TTS的引擎包名(可配):TTS线定包名后改这一处即可,缺席自动回退系统默认
        const val NAILONG_TTS_ENGINE = "com.nailong.tts"

        private var ui: Ui? = null

        @JvmField
        @Volatile
        var rms: Float = 0f // 识别音量0..1，驱动会话页波形

        @JvmField
        @Volatile
        var awakeUntil: Long = 0

        @JvmField
        @Volatile
        var speaking: Boolean = false      // 半双工：我说话时绝不采集/识别自己的声音

        @JvmField
        @Volatile
        var speakDoneAt: Long = 0

        @JvmField
        @Volatile
        var speakStartAt: Long = 0

        @JvmField
        @Volatile
        var lastSpoken: String = "" // 回声过滤：自己刚说的话被识别回来要丢弃

        @JvmStatic
        fun awake(): Boolean { return System.currentTimeMillis() < awakeUntil }

        @JvmStatic
        fun wake() { awakeUntil = System.currentTimeMillis() + 90_000 }

        /** 回声过滤：识别结果与奶龙刚说的话高度重合 = 自己的声音，丢弃防自问自答循环。 */
        @JvmStatic
        fun isEcho(heard: String?): Boolean {
            val h = norm(heard); val sp = norm(lastSpoken)
            if (h.length < 3 || sp.isEmpty()) return false
            if (sp.contains(h) || h.contains(sp)) return true
            var hit = 0
            for (i in 0 until h.length - 1)
                if (sp.contains(h.substring(i, i + 2))) hit++
            val ratio = hit / Math.max(1, h.length - 1).toDouble()
            return ratio > 0.55
        }

        private fun norm(t: String?): String {
            if (t == null) return ""
            return t.replace(Regex("[\\s，。！？、,.!?…·:：;；\"'“”‘’()（）]"), "")
        }

        @JvmStatic
        fun localReply(heard: String?): String {
            if (heard.isNullOrEmpty()) return "奶龙没听清，你再说一遍。"
            if (heard.contains("奶龙")) return "在呢，奶龙听到了。你说的是：" + heard
            return "奶龙听到了，你说的是：" + heard + "。云端大脑通道还在接，先确认我能听见你。"
        }
    }
}
