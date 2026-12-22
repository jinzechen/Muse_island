package io.github.jinzechen.museisland

/**
 * 音量键到底该归谁，纯逻辑一张表（2026-12-21 真机「按了调小电话」之后）。
 *
 * 先说清补丁 16 那三处为什么没钉住，不然下一个人还会往 volumeControlStream
 * 上使劲。`setVolumeControlStream` 设的不是命令，是**建议**：PhoneWindow 把它
 * 存成 mVolumeControlStreamType，按键没人处理时连同事件一起交给系统，系统在
 * AudioService.getActiveStreamType() 里选流。那函数第一条规矩就是「在通话态
 * （telecom 通话中，或模式是 IN_COMMUNICATION / IN_CALL）就强制 STREAM_VOICE_CALL，
 * 蓝牙 SCO 时强制 SCO」，建议值根本轮不到看。Chromium 一开麦就把模式切成
 * IN_COMMUNICATION，所以会话窗和 Activity 那两处钉法在通话里必然失效，跟窗口
 * 是不是 Activity 没关系——会话窗的 Window 一样是 PhoneWindow，建议值照样送达，
 * 只是照样被覆盖。
 *
 * 所以这张表的立场很简单：通话里音量键咱们自己接、自己调实际出声那路，
 * 不跟系统选流的规矩打架；通话外一律放行，一个键都不劫持。
 *
 * 常量用安卓原值（KEYCODE_VOLUME_UP=24、DOWN=25、ACTION_DOWN=0、
 * STREAM_VOICE_CALL=0、STREAM_MUSIC=3），这样这份文件不依赖安卓，
 * 离机能真跑桩测。调用方传进来的就是 KeyEvent 的原值，不用翻译。
 */
object VolumeKeyPolicy {
    const val PASS = 0      // 不是咱们的事，放行给系统
    const val CONSUME = 1   // 吃掉但不调（通话里音量键的抬起，免得系统再处理一遍）
    const val RAISE = 2
    const val LOWER = 3

    const val KEY_VOLUME_UP = 24
    const val KEY_VOLUME_DOWN = 25
    const val ACTION_DOWN = 0
    const val STREAM_VOICE_CALL = 0
    const val STREAM_MUSIC = 3

    /**
     * callActive 含拨号和接通中，不只接通后：Chromium 开麦那一刻模式就已经是
     * 通话态了，接通前按音量键系统一样弹小电话，而他接下来听到的还是媒体那路。
     * 长按连发靠 ACTION_DOWN 的 repeat 事件，一发调一格，跟系统手感一致。
     */
    fun decide(keyCode: Int, action: Int, callActive: Boolean): Int {
        if (!callActive) return PASS
        if (keyCode != KEY_VOLUME_UP && keyCode != KEY_VOLUME_DOWN) return PASS
        if (action != ACTION_DOWN) return CONSUME
        return if (keyCode == KEY_VOLUME_UP) RAISE else LOWER
    }

    /**
     * 他听到的那路是谁，看下行链的实际路由，不写死。
     *
     * 主链是通话前预建的 AudioContext：Chromium 在建流那一刻按
     * communication_mode_is_on_ 定 usage，预建时还没开麦，所以是 MEDIA，
     * 环形缓冲和 direct 兜底都进同一个 ctx，听到的就是 STREAM_MUSIC。
     * 唯一的例外是 native-keeper——AudioContext 建不出来时把 <audio> 元素
     * 解除静音直出，那条流是在通话态里开的，usage 是 VOICE_COMMUNICATION，
     * 这时候调媒体才是调错路。路由未知（none/err/还没轮询到）按主链算，
     * 因为 keeper 兜底一成立轮询就会把 route 报上来，窗口只有一轮。
     */
    fun streamForRoute(route: String): Int =
        if (route.startsWith("native-keeper")) STREAM_VOICE_CALL else STREAM_MUSIC
}
