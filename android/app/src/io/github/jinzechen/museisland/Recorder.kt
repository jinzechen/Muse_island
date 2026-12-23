package io.github.jinzechen.museisland

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaRecorder
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.util.Arrays

/**
 * 持续录音（默认关，使用者在 App 里亲手打开才跑，见 AppConfig）：
 * 16kHz PCM -> AAC 16kbps，20 秒一个分段。配了自备服务器就直传并删本地，
 * 没配就直接删，录音只供本地人声检测；本地分段最多留一分钟兜底清理。
 * 别人（输入法、通话）在用麦的时候让麦，不抢。流量估算：16kbps 约 173MB/天，
 * 开之前想清楚。录自己和身边的人之前，先看你所在地的法律。
 */
class Recorder(ctx: Context, private val listener: WakeListener?) {
    interface WakeListener {
        fun onWakeCandidate()
        fun onVoice()
    }

    private val ctx: Context = ctx.applicationContext

    @Volatile
    private var running = false
    private var thread: Thread? = null
    @Volatile private var generation = 0
    @Volatile private var activeRecord: AudioRecord? = null

    @Volatile
    @JvmField
    internal var bytesWritten = 0L

    @Volatile
    @JvmField
    internal var currentSegment = ""

    @Volatile
    @JvmField
    internal var lastError = false

    @Volatile
    @JvmField
    internal var lastVoiceAt = 0L

    @Synchronized
    fun start() {
        if (running) return
        running = true
        val gen = ++generation
        thread = Thread({ loop(gen) }, "museisland-recorder").also { it.start() }
    }

    @Synchronized
    fun stop() {
        // s78:键盘起要当场还麦。旧版只翻旗+interrupt，阻塞在 read
        // 的线程还持着 AudioRecord，输入法语音照样被占。
        running = false
        generation++
        val rec = activeRecord; activeRecord = null
        if (rec != null) {
            try { rec.stop() } catch (ignored: Exception) {}
            try { rec.release() } catch (ignored: Exception) {}
        }
        thread?.interrupt()
    }

    fun isRunning(): Boolean {
        return running
    }

    /** 状态不假活：真持麦才算在录。让麦等待时 running 旗还是
     *  true，但 activeRecord 已释放，主页不许报「录音守护中」。 */
    fun isHoldingMic(): Boolean = running && activeRecord != null

    private fun dir(): File {
        val d = File(ctx.filesDir, "recordings")
        if (!d.exists()) d.mkdirs()
        return d
    }

    private fun loop(gen: Int) { while (running && gen == generation) { if (!loopOnce(gen)) break } }

    private fun loopOnce(gen: Int): Boolean {
        // 不抢键盘/其他App:别人录音时不持麦等待,结束才恢复
        while (running && gen == generation) {
            val am0 = ctx.getSystemService(android.media.AudioManager::class.java)
            val other = try { am0?.activeRecordingConfigurations?.isNotEmpty() == true }
                catch (ignored: Exception) { false }
            if (!other) break
            try { Thread.sleep(700) } catch (ignored: Exception) {}
        }
        if (!running || gen != generation) return false
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        var rec: AudioRecord? = null
        var codec: MediaCodec? = null
        var out: FileOutputStream? = null
        var segFile: File? = null
        try {
            // VOICE_COMMUNICATION + AEC/降噪/增益：回声消除，尽量不采自己的外放声
            rec = AudioRecord(
                MediaRecorder.AudioSource.MIC, SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                Math.max(minBuf, SAMPLE_RATE * 2)
            )
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                lastError = true
                Log.e(TAG, "AudioRecord init failed")
                return false
            }
            val fmt = MediaFormat.createAudioFormat(
                MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, 1
            )
            fmt.setInteger(MediaFormat.KEY_BIT_RATE, 16000)
            fmt.setInteger(
                MediaFormat.KEY_AAC_PROFILE,
                MediaCodecInfo.CodecProfileLevel.AACObjectLC
            )
            fmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, SAMPLE_RATE * 2)
            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            try {
                val sid = rec.audioSessionId
                if (android.media.audiofx.AcousticEchoCanceler.isAvailable()) {
                    val aec = android.media.audiofx.AcousticEchoCanceler.create(sid)
                    if (aec != null) {
                        aec.enabled = true
                        Log.i(TAG, "AEC on")
                    }
                } else Log.w(TAG, "AEC not available, half-duplex mute covers")
                if (android.media.audiofx.NoiseSuppressor.isAvailable()) {
                    val ns = android.media.audiofx.NoiseSuppressor.create(sid)
                    if (ns != null) ns.enabled = true
                }
            } catch (e: Exception) {
                Log.w(TAG, "AEC init", e)
            }
            activeRecord = rec
            rec.startRecording()
            Log.i(TAG, "recording AAC 16kbps, segment 20s, upload+delete local")
            val buf = ShortArray(SAMPLE_RATE / 10)
            var segStart = 0L
            var loudSince = 0L
            var voiceNotifiedAt = 0L
            val info = MediaCodec.BufferInfo()
            while (running && gen == generation) {
                // 让话筒：其他App/输入法在录音时立即释放麦克风，等它结束再恢复
                val amYield = ctx.getSystemService(android.media.AudioManager::class.java)
                val otherRecording = try {
                    amYield?.activeRecordingConfigurations?.any {
                        it.clientAudioSessionId != rec.audioSessionId
                    } == true
                } catch (ignored: Exception) { false }
                // 被系统并发策略静音 = 别人（输入法语音等）优先级更高，
                // 继续持着只会录静音还挡路，当场释放（上游 v40）
                val silenced = try {
                    android.os.Build.VERSION.SDK_INT >= 29 &&
                    amYield?.activeRecordingConfigurations?.any {
                        it.clientAudioSessionId == rec.audioSessionId && it.isClientSilenced
                    } == true
                } catch (ignored: Exception) { false }
                if (otherRecording || silenced) {
                    Log.i(TAG, "yield mic to other app, releasing silenced=" + silenced)
                    return true
                }
                val n = rec.read(buf, 0, buf.size)
                if (n <= 0) continue
                // 半双工+媒体检测：助手外放/其他APP播放视频时采集静音，
                // 不收扬声器声音、不把视频声录进去（23:25 用户要求）
                val am = ctx.getSystemService(android.media.AudioManager::class.java)
                val mediaPlaying = try { am != null && am.isMusicActive } catch (ignored: Exception) { false }
                if (VoiceSession.speaking
                    || System.currentTimeMillis() - VoiceSession.speakDoneAt < 1200
                    || mediaPlaying
                ) {
                    Arrays.fill(buf, 0, n, 0.toShort())
                }
                val now = System.currentTimeMillis()
                if (out == null || now - segStart >= SEGMENT_MS) {
                    if (out != null) {
                        out.close()
                        Uploader.uploadAndDelete(ctx, segFile!!)
                    }
                    segFile = File(dir(), "seg-" + now + ".aac")
                    currentSegment = segFile.name
                    out = FileOutputStream(segFile)
                    segStart = now
                }
                val curOut = out!!
                var energy = 0L
                for (i in 0 until n) energy += Math.abs(buf[i].toInt())
                val avg = energy / n
                level = (avg / 5000f).coerceIn(0f, 1f); levelAt = now
                if (avg > 1200) voiceAt = now
                if (avg > 1200) {
                    lastVoiceAt = now
                    if (now - voiceNotifiedAt > 5000) {
                        voiceNotifiedAt = now
                        listener?.onVoice()
                    }
                    if (loudSince == 0L) loudSince = now
                    else if (now - loudSince > 800) {
                        loudSince = 0
                        listener?.onWakeCandidate()
                    }
                } else loudSince = 0
                // PCM -> AAC
                val inIdx = codec.dequeueInputBuffer(5000)
                if (inIdx >= 0) {
                    val input = codec.getInputBuffer(inIdx)!!
                    input.clear()
                    for (i in 0 until n) input.putShort(buf[i])
                    codec.queueInputBuffer(inIdx, 0, n * 2, now * 1000, 0)
                }
                var outIdx: Int
                while (codec.dequeueOutputBuffer(info, 0).also { outIdx = it } >= 0) {
                    val ob = codec.getOutputBuffer(outIdx)!!
                    val data = ByteArray(info.size)
                    ob.position(info.offset)
                    ob.get(data)
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && info.size > 0) {
                        curOut.write(adtsHeader(info.size))
                        curOut.write(data)
                        bytesWritten += info.size + 7
                    }
                    codec.releaseOutputBuffer(outIdx, false)
                }
            }
        } catch (e: Exception) {
            lastError = true
            Log.e(TAG, "record loop error", e)
        } finally {
            if (!running) { /* stopping */ }
            try {
                out?.close()
            } catch (ignored: Exception) {
            }
            val sf = segFile
            if (sf != null && sf.exists()) Uploader.uploadAndDelete(ctx, sf)
            try {
                if (codec != null) {
                    codec.stop()
                    codec.release()
                }
            } catch (ignored: Exception) {
            }
            if (activeRecord === rec) activeRecord = null
            if (rec != null) {
                try { rec.stop() } catch (ignored: Exception) {}
                try { rec.release() } catch (ignored: Exception) {}
            }
            if (running && gen == generation) try { Thread.sleep(2000) } catch (ignored: Exception) {}
        }
        return running && gen == generation
    }

    companion object {
        private const val TAG = "IslandRecorder"
        @Volatile var level = 0f
        @Volatile var levelAt = 0L
        @Volatile var voiceAt = 0L
        internal const val SAMPLE_RATE = 16000
        private const val SEGMENT_MS = 20_000L

        private fun adtsHeader(payload: Int): ByteArray {
            val len = payload + 7
            val h = ByteArray(7)
            h[0] = 0xFF.toByte()
            h[1] = 0xF1.toByte()
            h[2] = ((1 shl 6) or (8 shl 2)).toByte() // AAC LC, 16kHz idx=8, mono below
            h[3] = ((1 shl 6) or (len shr 11)).toByte()
            h[4] = (len shr 3).toByte()
            h[5] = ((len and 7) shl 5 or 0x1F).toByte()
            h[6] = 0xFC.toByte()
            return h
        }
    }
}
