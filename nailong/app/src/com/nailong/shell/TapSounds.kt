package com.nailong.shell

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import kotlin.random.Random

/**
 * 点奶龙的三个音效（用户 2026-12-21 亲手给的素材，自用不分发）：
 * 吼啦、干巴呆、奶龙爆笑（全长 2.7 秒），点一下随机一个，不连着
 * 重复。进包前用 ffmpeg 按 loudnorm 实测把三段拉到同一个响度
 * （-15 LUFS，爆笑原本响约 4 LU、峰值高 5.3dB），数字在实施记录/04。
 *
 * 取舍写清：音效走媒体声道（USAGE_MEDIA，和通话确认过的声道一个），
 * **不申请音频焦点**。申请焦点哪怕是短暂的，系统也可能去压通话那条
 * 链；不申请就是老老实实混音，通话不断、不静音、不抖。通话中他亲手
 * 点岛照样放——没叫不说话管的是奶龙自己开口，他点下去的东西不算——
 * 但通话中音量收着（0.5），别盖住正在说的那句。连点时先停上一段
 * 再放新的，不叠成一锅。
 *
 * 自动出声的入口只有一个，就是对视爆笑（playEyeContactLaugh）：用户
 * 2026-12-21 点名要的彩蛋，两只眼睛真对上、两边又都安静时才来，
 * 音量比点岛通话档再低一点（0.4）。判定和节制在 EyeContactPolicy，
 * 这里只管放声音；正在放用户亲手点的音效时它让路，不打断。
 */
object TapSounds {
    private val FILES = arrayOf("sounds/hola.wav", "sounds/gambade.wav", "sounds/laugh.wav")
    private val NAMES = arrayOf("吼啦", "干巴呆", "奶龙爆笑")
    private val picker = SoundPicker(FILES.size)
    private var player: MediaPlayer? = null

    /** [where] 进日志（岛左/岛右/主页），真机验收时点没点中看这行。 */
    @Synchronized
    fun playRandom(ctx: Context, where: String) {
        val inCall = FocusNotif.inCallNow
        val i = picker.next { n -> Random.nextInt(n) }
        val vol = if (inCall) 0.5f else 0.9f
        if (play(ctx, i, vol))
            RunLog.i("按钮", "你点了奶龙（" + where + "），随机音效=" + NAMES[i] +
                " 通话=" + inCall + " 音量=" + vol + "（媒体声道，没抢焦点）")
    }

    /**
     * 对视爆笑指定播爆笑那段（不随机，笑错成吼啦因果就断了）。音量 0.4，
     * 比通话中点岛的 0.5 再收一点——彩蛋是偷笑，不是抢话。用户刚点过
     * 奶龙、音效还在放时直接让路返回 false，判定那边这段不重试。
     */
    @Synchronized
    fun playEyeContactLaugh(ctx: Context): Boolean {
        val cur = player
        if (cur != null && try { cur.isPlaying } catch (e: Exception) { false }) {
            RunLog.i("通话", "对视爆笑让路：你刚点的音效还在放，这次不叠")
            return false
        }
        return play(ctx, LAUGH, 0.4f)
    }

    private const val LAUGH = 2

    /** 现成播放路径，点岛和对视爆笑共用：媒体声道、不申请焦点、不叠声。 */
    private fun play(ctx: Context, i: Int, vol: Float): Boolean {
        return try {
            player?.let { try { it.stop() } catch (ignored: Exception) {}; it.release() }
            val p = MediaPlayer()
            player = p
            p.setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build())
            // assets 里的 wav 可能被 aapt 压过，openFd 会直接抛；落一份到
            // 缓存目录再播，第一次点才拷，几百 KB
            val f = java.io.File(ctx.cacheDir, FILES[i].replace('/', '-'))
            if (!f.exists() || f.length() == 0L)
                ctx.assets.open(FILES[i]).use { input -> f.outputStream().use { input.copyTo(it) } }
            p.setDataSource(f.absolutePath)
            p.setVolume(vol, vol)
            p.setOnCompletionListener {
                synchronized(this) { if (player === it) player = null }
                it.release()
            }
            p.setOnErrorListener { mp, what, extra ->
                RunLog.w("按钮", "音效没放出来 " + NAMES[i] + " what=" + what + " extra=" + extra)
                mp.release(); true
            }
            p.prepare()
            p.start()
            true
        } catch (e: Exception) {
            RunLog.w("按钮", "音效没放出来 " + NAMES[i] + "：" + e.message)
            false
        }
    }
}
