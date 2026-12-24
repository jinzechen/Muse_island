package io.github.jinzechen.museisland

/**
 * 岛融状态栏几何算法（纯逻辑，不碰 Android，桩测可直跑）。
 * 常态边框完全在状态栏高度内：y=0、高=状态栏高、底边不垂进内容区。
 * 内容分居摄像头两侧（HIG live-activities Compact：贴紧摄像头、尽量窄、
 * 不遮状态栏关键信息）：左形象贴挖孔左侧，状态字在挖孔右侧同行，
 * 右形象通话时在字右侧；spacer 正对挖孔，字永不压摄像头。
 * 右缘钳制给信号/WiFi/电池/VPN/网速留位，左缘天然避开时间/通知图标。
 */
object IslandGeometryPolicy {
    data class Geom(val x: Int, val width: Int, val height: Int,
                    val labelWidth: Int, val spacerWidth: Int, val avatarSize: Int)

    /** 形象直径硬钳制:不超过状态栏高减上下各7dp边距,封顶24dp。
     *  本机状态栏152px/47dp -> 24dp,上下各留约11.5dp,形象完全在状态栏内。 */
    fun avatarSize(statusBarH: Int, density: Float): Int {
        fun dp(v: Int) = (v * density).toInt()
        return minOf(dp(24), statusBarH - dp(14)).coerceAtLeast(dp(16))
    }

    fun compute(screenW: Int, statusBarH: Int, cutLeft: Int, cutRight: Int,
                density: Float, textMeasuredW: Int, inCall: Boolean,
                expandedWidthPx: Int): Geom {
        fun dp(v: Int) = (v * density).toInt()
        val cutW = (cutRight - cutLeft).coerceAtLeast(dp(18))
        val spacer = cutW + dp(4)
        if (expandedWidthPx > 0) { // 字幕/面板临时展开：居中对挖孔向下长
            val w = expandedWidthPx.coerceAtMost(screenW - dp(16))
            val cx = (cutLeft + cutRight) / 2
            return Geom((cx - w / 2).coerceAtLeast(dp(8)), w, statusBarH,
                dp(if (inCall) 42 else 68), spacer, avatarSize(statusBarH, density))
        }
        val avatar = avatarSize(statusBarH, density); val gap = dp(2); val padL = dp(6); val padR = dp(8)
        val labelMax = dp(if (inCall) 42 else 68)
        var labelW = textMeasuredW.coerceIn(dp(20), labelMax)
        val leftExtent = padL + avatar + gap
        var rightExtent = gap + labelW + (if (inCall) gap + avatar else 0) + padR
        // 右缘不进状态图标区（信号/WiFi/电池/VPN/网速）：先缩字
        val maxRight = screenW - dp(92)
        val over = cutRight + rightExtent - maxRight
        if (over > 0) {
            val cut = minOf(over, labelW - dp(20))
            labelW -= cut; rightExtent -= cut
        }
        val x = (cutLeft - leftExtent).coerceAtLeast(dp(84)) // 左不碰时间/通知
        val width = (cutRight + rightExtent) - x
        return Geom(x, width, statusBarH, labelW, spacer, avatar)
    }
}
