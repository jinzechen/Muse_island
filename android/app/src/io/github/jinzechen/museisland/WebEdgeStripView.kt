package io.github.jinzechen.museisland

import android.content.Context
import android.view.MotionEvent
import android.view.View

/**
 * 网页态原生边缘带（上游私人版 v31-v36 真机定数同步）。
 *
 * 旧路只有 WebView 自己身上的触摸监听。全面屏手势守在屏幕最边上，
 * 起手可能先被系统吃掉或中途抢走，WebView 判不到一记完整的朝里滑。
 * 会话窗层级在网页窗之上，在会话层左右各放一条 56dp 透明带贴边，
 * 触摸先到自己手里。判定复用 EdgeGestures.judge 一张表，朝里滑够线
 * 才回长按页；纵向明显占优整串放行（误退收窄）。
 *
 * 点击让行两条路：带只守屏幕中段，上下图标区不进带（AssistantSession
 * 的 top/bottom margin），点按直达网页；带内没成立的短点按原样转发
 * 给 WebView（onTap），滑退不能挡点击，图标在带里也能按。
 * 苹果 HIG gestures.md › Best practices：tap 激活控件的预期不许被
 * 自定义手势吞掉，也不与系统 UI 手势冲突。
 *
 * 只在网页态可见并进触摸区；面板/圈选/岛态全隐身，不吃任何触摸。
 */
class WebEdgeStripView(
    ctx: Context,
    private val side: EdgeGestures.Swipe,
    private val onClaim: () -> Unit,
    // 带里点按转发给网页：没成立的短点按原样补给 WebView
    private val onTap: ((Float, Float) -> Unit)? = null,
    // 上游 v39：带里长按选字。按住不动过长按线就把整串触摸转发给
    // 网页，不再整串吃掉——贴边文字以前长按永远选不中、复制弹不出来。
    private val onStream: ((Int, Float, Float) -> Unit)? = null
) : View(ctx) {
    private var downX = 0f
    private var downY = 0f
    private var downAt = 0L
    private var claimed = false
    private var rejected = false
    private var streaming = false   // 长按成立，整串已转交网页选字
    private var previewing = false  // v50 18dp只预览不锁方向

    override fun onTouchEvent(e: MotionEvent): Boolean {
        val d = resources.displayMetrics.density
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.rawX; downY = e.rawY; downAt = e.eventTime
                claimed = false; rejected = false; streaming = false; previewing = false
                RunLog.i("按钮", "原生边缘带 DOWN " + side + " x=" + (e.rawX / d).toInt() + "dp")
            }
            MotionEvent.ACTION_MOVE -> {
                if (claimed) { // s68 跟手段
                    val dx = (e.rawX - downX) / d; val dy = (e.rawY - downY) / d
                    WebCapsule.get(context).predictiveProgress(
                        if (side == EdgeGestures.Swipe.LEFT_IN) 1 else
                        if (side == EdgeGestures.Swipe.RIGHT_IN) -1 else 0,
                        when (side) {
                            EdgeGestures.Swipe.LEFT_IN -> dx
                            EdgeGestures.Swipe.RIGHT_IN -> -dx
                            EdgeGestures.Swipe.BOTTOM_IN -> -dy
                            EdgeGestures.Swipe.TOP_IN -> dy
                        })
                    return true
                }
                if (streaming) { onStream?.invoke(e.actionMasked, e.rawX, e.rawY); return true }
                // 长按选字：按住 >450ms 且没挪出 12dp，整串转交网页，
                // 先补一记 DOWN 让网页从长按点起选，之后 MOVE/UP 原样转发
                if (!claimed && onStream != null && e.eventTime - downAt > 450 &&
                    kotlin.math.abs(e.rawX - downX) / d < 12f &&
                    kotlin.math.abs(e.rawY - downY) / d < 12f) {
                    streaming = true
                    RunLog.i("按钮", "原生边缘带长按转交网页选字 " + side)
                    onStream.invoke(MotionEvent.ACTION_DOWN, downX, downY)
                    onStream.invoke(MotionEvent.ACTION_MOVE, e.rawX, e.rawY)
                    return true
                }
                // 角落跨轴：左右带中段底端上滑、上下带横滑，纵/横判定
                // 拒了整串会被吃。占优方向够远也认退出。
                if (!claimed) {
                    val dx = (e.rawX - downX) / d; val dy = (e.rawY - downY) / d
                    val hDp = resources.displayMetrics.heightPixels / d
                    val sy = downY / d
                    val cross = (sy >= hDp - 220f && dy <= -56f &&
                        kotlin.math.abs(dy) >= 1.8f * kotlin.math.abs(dx)) ||
                        ((side == EdgeGestures.Swipe.TOP_IN ||
                          side == EdgeGestures.Swipe.BOTTOM_IN) &&
                         kotlin.math.abs(dx) >= 48f &&
                         kotlin.math.abs(dx) >= 1.5f * kotlin.math.abs(dy))
                    if (cross) {
                        claimed = true
                        RunLog.i("按钮", "原生边缘带跨轴滑成立 " + side +
                            " 位移=(" + dx.toInt() + "," + dy.toInt() + ")dp → 回长按页")
                        // s68:锁定后跟手，松手过线才 onClaim（见 UP）
                        WebCapsule.get(context).predictiveProgress(
                            if (side == EdgeGestures.Swipe.LEFT_IN) 1 else
                            if (side == EdgeGestures.Swipe.RIGHT_IN) -1 else 0,
                            kotlin.math.abs(dx))
                    }
                }
                if (!claimed && !rejected &&
                    (side == EdgeGestures.Swipe.LEFT_IN || side == EdgeGestures.Swipe.RIGHT_IN)) {
                    val pdx = (e.rawX - downX) / d; val pdy = (e.rawY - downY) / d
                    val inwardP = if (side == EdgeGestures.Swipe.LEFT_IN) pdx else -pdx
                    if (inwardP >= EdgeGestures.PREVIEW_DP &&
                        kotlin.math.abs(pdx) > kotlin.math.abs(pdy)) {
                        previewing = true
                        WebCapsule.get(context).predictiveProgress(
                            if (side == EdgeGestures.Swipe.LEFT_IN) 1 else -1, inwardP)
                    } else if (previewing && inwardP < EdgeGestures.PREVIEW_DP) {
                        previewing = false
                        WebCapsule.get(context).predictiveCancel() // 滑回取消
                    }
                }
                if (!claimed && !rejected) {
                    when (EdgeGestures.judge(side, (e.rawX - downX) / d, (e.rawY - downY) / d)) {
                        EdgeGestures.Verdict.CLAIM -> {
                            claimed = true
                            RunLog.i("按钮", "原生边缘带朝里滑成立 " + side +
                                " 朝里=" + kotlin.math.abs((e.rawX - downX) / d).toInt() +
                                "dp → 回长按页")
                            // s68:锁定后跟手，松手过线才 onClaim（见 UP）
                            WebCapsule.get(context).predictiveProgress(
                                if (side == EdgeGestures.Swipe.LEFT_IN) 1 else
                                if (side == EdgeGestures.Swipe.RIGHT_IN) -1 else 0,
                                kotlin.math.abs((e.rawX - downX) / d))
                        }
                        EdgeGestures.Verdict.REJECT -> { rejected = true
                            if (previewing) { previewing = false
                                WebCapsule.get(context).predictiveCancel() } }
                        EdgeGestures.Verdict.PENDING -> {}
                    }
                }
            }
            MotionEvent.ACTION_UP -> {
                if (claimed) { // s68 松手判定：过线提交动画，未过回弹
                    claimed = false
                    val dx = (e.rawX - downX) / d; val dy = (e.rawY - downY) / d
                    val inward = when (side) {
                        EdgeGestures.Swipe.LEFT_IN -> dx
                        EdgeGestures.Swipe.RIGHT_IN -> -dx
                        EdgeGestures.Swipe.BOTTOM_IN -> -dy
                        EdgeGestures.Swipe.TOP_IN -> dy
                    }
                    val vel = inward * 1000f / maxOf(1L, e.eventTime - downAt)
                    if (PredictiveBack.commit(inward, vel)) {
                        WebCapsule.get(context).predictiveCommit("边缘带 " + side)
                    } else {
                        RunLog.i("按钮", "预测返回取消回弹 边缘带 inward=" + inward.toInt() + "dp")
                        WebCapsule.get(context).predictiveCancel()
                    }
                    return true
                }
                if (streaming) {
                    streaming = false
                    onStream?.invoke(MotionEvent.ACTION_UP, e.rawX, e.rawY)
                    return true
                }
                if (!claimed) RunLog.i("按钮", "原生边缘带 UP 未成立 " + side +
                    " 起手=(" + (downX / d).toInt() + "," + (downY / d).toInt() +
                    ")dp 位移=(" + ((e.rawX - downX) / d).toInt() + "," +
                    ((e.rawY - downY) / d).toInt() + ")dp")
                // 抬手补判：快速一甩 MOVE 可能只来一两帧，没够线就抬手了
                if (!claimed) {
                    val dx = (e.rawX - downX) / d; val dy = (e.rawY - downY) / d
                    if (EdgeGestures.judge(side, dx, dy) == EdgeGestures.Verdict.CLAIM) {
                        val inward = when (side) {
                            EdgeGestures.Swipe.LEFT_IN -> dx
                            EdgeGestures.Swipe.RIGHT_IN -> -dx
                            EdgeGestures.Swipe.BOTTOM_IN -> -dy
                            EdgeGestures.Swipe.TOP_IN -> dy
                        }
                        val vel = inward * 1000f / maxOf(1L, e.eventTime - downAt)
                        RunLog.i("按钮", "原生边缘带抬手补判 " + side + " inward=" +
                            inward.toInt() + "dp vel=" + vel.toInt())
                        WebCapsule.get(context).predictiveProgress(
                            if (side == EdgeGestures.Swipe.LEFT_IN) 1 else
                            if (side == EdgeGestures.Swipe.RIGHT_IN) -1 else 0, inward)
                        // v50:认领≠提交,过72dp/甩速才退,未过回弹
                        if (PredictiveBack.commit(inward, vel))
                            WebCapsule.get(context).predictiveCommit("边缘带抬手补判 " + side)
                        else WebCapsule.get(context).predictiveCancel()
                        previewing = false
                    } else if (kotlin.math.abs(dx) < 10f && kotlin.math.abs(dy) < 10f &&
                        e.eventTime - downAt < 500) {
                        RunLog.i("按钮", "原生边缘带点按转发网页 " + side +
                            " (" + (downX / d).toInt() + "," + (downY / d).toInt() + ")dp")
                        onTap?.invoke(downX, downY)
                    }
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                if (claimed || previewing) { claimed = false; previewing = false
                    WebCapsule.get(context).predictiveCancel() }
                if (streaming) { streaming = false
                    onStream?.invoke(MotionEvent.ACTION_CANCEL, e.rawX, e.rawY) }
                RunLog.i("按钮", "原生边缘带 CANCEL " + side + "（系统抢走这一串）")
            }
        }
        return true
    }
}
