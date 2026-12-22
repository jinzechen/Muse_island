package io.github.jinzechen.museisland

import android.content.Context
import android.media.AudioManager
import android.view.KeyEvent

/**
 * s113音量策略:听到与键调一致,媒体路优先,真电话不碰。
 * 通话(含拨号)中助手自有窗口内真拦截音量键,调实际出声那路
 * (VolumeKeyPolicy:主链媒体路,keeper兜底通话路),DOWN/UP都吃防系统再处理;
 * 通话外一律放行归系统。别App里靠watchdog所有权判定把模式掰回媒体,
 * 不再假装全机媒体路——Chromium刚顶回通信态的短窗口如实列真机验。
 */
object VolumeKeys {
    @Volatile var route: String = "none"
    @Volatile var callActive: Boolean = false // WebCapsule写入,含拨号期
    fun handle(ctx: Context, event: KeyEvent, where: String): Boolean {
        if (!callActive) ensured = false
        val d = VolumeKeyPolicy.decide(event.keyCode, event.action, callActive)
        if (d == VolumeKeyPolicy.PASS) return false
        if (d == VolumeKeyPolicy.CONSUME) return true
        return try {
            val am = ctx.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            if (am.mode == AudioManager.MODE_IN_CALL) return false // 真电话不碰
            val stream = VolumeKeyPolicy.streamForRoute(route)
            val dir = if (d == VolumeKeyPolicy.RAISE) AudioManager.ADJUST_RAISE
                else AudioManager.ADJUST_LOWER
            // 双路同步:媒体/通话哪路出声都跟键走,另一路不贴底(实数10/150+1/11)
            am.adjustStreamVolume(AudioManager.STREAM_MUSIC, dir,
                if (stream == AudioManager.STREAM_MUSIC) AudioManager.FLAG_SHOW_UI else 0)
            am.adjustStreamVolume(AudioManager.STREAM_VOICE_CALL, dir,
                if (stream == AudioManager.STREAM_VOICE_CALL) AudioManager.FLAG_SHOW_UI else 0)
            RunLog.i("通话", "音量键(" + where + ")调" +
                (if (stream == AudioManager.STREAM_MUSIC) "媒体路" else "通话路(keeper)") +
                " route=" + route)
            true
        } catch (e: Exception) { false }
    }

    /** 通话起只抬不降:媒体<45%/通话<50%抬到该档,免得贴底听不清。 */
    @Volatile private var ensured = false
    fun ensureAudible(ctx: Context) {
        if (ensured) return; ensured = true
        try {
            val am = ctx.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            if (am.mode == AudioManager.MODE_IN_CALL) return
            for ((stream, frac) in listOf(AudioManager.STREAM_MUSIC to 0.45f,
                    AudioManager.STREAM_VOICE_CALL to 0.5f)) {
                val max = am.getStreamMaxVolume(stream)
                val cur = am.getStreamVolume(stream)
                val floor = (max * frac).toInt()
                if (cur < floor) {
                    am.setStreamVolume(stream, floor, 0)
                    RunLog.i("通话", "音量抬档 stream=" + stream + " " + cur + "->" + floor + "/" + max)
                }
            }
        } catch (e: Exception) {}
    }
}
