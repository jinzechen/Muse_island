package io.github.jinzechen.museisland

import android.content.Context
import android.view.MotionEvent
import android.view.View

/**
 * 网页态原生边缘带（2026-12-22 用户反馈：网页能显示了，四向滑都退不出）。
 *
 * 旧路只有 WebView 自己身上的触摸监听、带宽 20dp。HyperOS 的全面屏
 * 手势（FSG）就守在屏幕最边上，起手很可能先被系统吃掉或中途抢走
 * （探针日志里 DOWN 没有、CANCEL 有，就是这种），WebView 根本判不到
 * 一记完整的朝里滑。会话窗层级在网页窗之上（211000 对 111000），
 * 在会话层左右各放一条透明带（避开系统 24dp，带宽 32dp），触摸先到自己手里，不跟
 * 网页窗抢、也不等 WebView 回报。判定复用 EdgeGestures.triggered 一张表，
 * 朝里横移够线才回长按页；带里纵向滑不触发（整串吃掉这一条窄带，
 * 内容区滚动一点不受影响）。WebView 那条监听保留作备份。
 *
 * 只在网页态可见并进触摸区；面板/圈选/岛态全隐身，不吃任何触摸。
 */
class WebEdgeStripView(
    ctx: Context,
    private val side: EdgeGestures.Swipe,
    private val onClaim: () -> Unit
) : View(ctx) {
    private var downX = 0f
    private var downY = 0f
    private var claimed = false
    private var rejected = false

    override fun onTouchEvent(e: MotionEvent): Boolean {
        val d = resources.displayMetrics.density
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.rawX; downY = e.rawY
                claimed = false; rejected = false
                RunLog.i("按钮", "原生边缘带 DOWN " + side + " x=" + (e.rawX / d).toInt() + "dp")
            }
            MotionEvent.ACTION_MOVE -> {
                if (!claimed && !rejected) {
                    if (EdgeGestures.triggered(side, (e.rawX - downX) / d, (e.rawY - downY) / d)) {
                        claimed = true
                        RunLog.i("按钮", "原生边缘带朝里滑成立 " + side +
                            " 朝里=" + kotlin.math.abs((e.rawX - downX) / d).toInt() +
                            "dp → 回长按页")
                        onClaim()
                    }
                }
            }
            MotionEvent.ACTION_CANCEL ->
                RunLog.i("按钮", "原生边缘带 CANCEL " + side + "（系统抢走这一串）")
        }
        return true
    }
}
