package com.nailong.shell

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * 黑屏像素判据（五板斧黑屏轮，2026-12-22）。postVisualStateCallback
 * 只证明 Chromium 提交过一帧，不证明那帧不是黑的——15:12 五次点网页
 * 回调全到、用户整块黑。成功判据改问合成器实像素：无障碍截图裁网页
 * 卡缩放采样后算非背景占比和亮度方差，近纯背景判黑进自愈阶梯。
 * 纯函数无 Android 依赖，桩测构造像素数组验。阈值无榜样背书，
 * 日志记实数，真机分布不对只调这里。
 */
object FrameProbePolicy {
    /** WebView 背景色，黑帧就是这个色（WebCapsule 同值）。 */
    const val BG: Int = 0xFF101014.toInt()
    /** 通道差超过这个数算非背景像素，避开压缩/抖动噪点。 */
    const val CHANNEL_TOL = 24
    /** 非背景占比低于 0.3% 且亮度标准差低于 6 判黑。正常深色页
     *  有文字气泡输入框，非背景远高于此；骨架纯背景判黑是对的。 */
    const val NON_BG_MAX = 0.003
    const val LUM_STD_MAX = 6.0

    data class Stats(val nonBgRatio: Double, val lumMean: Double,
                     val lumStd: Double, val black: Boolean) {
        fun describe(): String =
            "像素 非背景=" + "%.2f".format(nonBgRatio * 100) + "% 亮度均值=" +
            "%.1f".format(lumMean) + " 方差=" + "%.1f".format(lumStd) +
            if (black) " 判黑" else " 不黑"
    }

    fun analyze(pixels: IntArray, bg: Int = BG): Stats {
        if (pixels.isEmpty()) return Stats(0.0, 0.0, 0.0, true)
        val br = (bg shr 16) and 0xFF; val bgc = (bg shr 8) and 0xFF; val bb = bg and 0xFF
        var nonBg = 0; var sum = 0.0; var sumSq = 0.0
        for (p in pixels) {
            val r = (p shr 16) and 0xFF; val g = (p shr 8) and 0xFF; val b = p and 0xFF
            if (abs(r - br) > CHANNEL_TOL || abs(g - bgc) > CHANNEL_TOL ||
                abs(b - bb) > CHANNEL_TOL) nonBg++
            val lum = 0.299 * r + 0.587 * g + 0.114 * b
            sum += lum; sumSq += lum * lum
        }
        val n = pixels.size.toDouble()
        val mean = sum / n
        val std = sqrt(maxOf(0.0, sumSq / n - mean * mean))
        val ratio = nonBg / n
        return Stats(ratio, mean, std, ratio < NON_BG_MAX && std < LUM_STD_MAX)
    }
}
