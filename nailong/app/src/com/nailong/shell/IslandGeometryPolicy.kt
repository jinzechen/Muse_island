package com.nailong.shell

/**
 * s266 岛融状态栏几何 + s267 椭圆胶囊（纯逻辑，不碰 Android，桩测可直跑）。
 * 常态是真胶囊：高=状态栏高-8dp、上下各留4dp、四角半径=高/2，
 * 完全在状态栏内不垂进内容区（v82 上平下圆像梯形，用户要四边R角）。
 * 内容分居摄像头两侧（HIG live-activities Compact：贴紧摄像头、尽量窄、
 * 不遮状态栏关键信息）：左龙贴挖孔左侧，状态字在挖孔右侧同行，
 * 右龙通话时在字右侧；spacer 正对挖孔，字永不压摄像头。
 * 右缘钳制给信号/WiFi/电池/VPN/网速留位，左缘天然避开时间/通知图标。
 */
object IslandGeometryPolicy {
    data class Geom(val x: Int, val width: Int, val height: Int,
                    val labelWidth: Int, val spacerWidth: Int, val avatarSize: Int,
                    val capsuleHeight: Int, val topInset: Int, val cornerRadius: Float, val padRight: Int = 0)

    /** 胶囊高:状态栏高减上下各4dp留白。本机152px/46.7dp->约38.7dp,
     *  近苹果Compact 36.67pt(live-activities Specifications)。 */
    fun capsuleHeight(statusBarH: Int, density: Float): Int {
        fun dp(v: Int) = (v * density).toInt()
        return (statusBarH - dp(8)).coerceAtLeast(dp(28))
    }
    fun topInset(statusBarH: Int, density: Float): Int =
        ((statusBarH - capsuleHeight(statusBarH, density)) / 2).coerceAtLeast(0)

    /** 形象直径:封顶26dp且不超胶囊高减12dp,上下同心边距约6.4dp。 */
    fun avatarSize(statusBarH: Int, density: Float): Int {
        fun dp(v: Int) = (v * density).toInt()
        return minOf(dp(26), capsuleHeight(statusBarH, density) - dp(12)).coerceAtLeast(dp(16))
    }

    fun compute(screenW: Int, statusBarH: Int, cutLeft: Int, cutRight: Int,
                density: Float, textMeasuredW: Int, inCall: Boolean,
                expandedWidthPx: Int): Geom {
        fun dp(v: Int) = (v * density).toInt()
        val cutW = (cutRight - cutLeft).coerceAtLeast(dp(18))
        val spacer = cutW + dp(4)
        val capH = capsuleHeight(statusBarH, density)
        val inset = topInset(statusBarH, density)
        if (expandedWidthPx > 0) { // 字幕/面板临时展开：居中对挖孔向下长,四边24dp R角
            val w = expandedWidthPx.coerceAtMost(screenW - dp(16))
            val cx = (cutLeft + cutRight) / 2
            return Geom((cx - w / 2).coerceAtLeast(dp(8)), w, statusBarH,
                dp(if (inCall) 24 else 30), spacer, avatarSize(statusBarH, density),
                capH, inset, dp(24).toFloat(), dp(4))
        }
        val avatar = avatarSize(statusBarH, density); val gap = dp(2)
        val padL = ((capH - avatar) / 2).coerceAtLeast(dp(4)) // 同心:左距=上下距
        val padR = dp(4) // s273右padding收窄,给网速让位
        val labelMax = dp(if (inCall) 24 else 30) // s273字宽上限收窄(live-activities尽量窄)
        var labelW = textMeasuredW.coerceIn(dp(16), labelMax)
        val leftExtent = padL + avatar + gap
        var rightExtent = gap + labelW + (if (inCall) gap + avatar else 0) + padR
        // 右缘不进状态图标区（信号/WiFi/电池/VPN/网速）：先缩字
        val maxRight = screenW - dp(156) // s273实测图标区150dp+6间隙,原92算少压网速
        val over = cutRight + rightExtent - maxRight
        if (over > 0) {
            val cut = minOf(over, labelW - dp(16))
            labelW -= cut; rightExtent -= cut
        }
        val x = (cutLeft - leftExtent).coerceAtLeast(dp(84)) // 左不碰时间/通知
        val width = (cutRight + rightExtent) - x
        // 常态半径=胶囊高/2:四边全R角的椭圆胶囊,不是上平下圆
        return Geom(x, width, statusBarH, labelW, spacer, avatar, capH, inset, capH / 2f, padR)
    }
}
