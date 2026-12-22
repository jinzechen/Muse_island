package io.github.jinzechen.museisland

import android.graphics.Rect
import android.view.accessibility.AccessibilityWindowInfo

/**
 * 键盘真高度的唯一可信源（v40 键盘干涉病根）。
 * 官方文档明说 FLAG_NOT_FOCUSABLE 窗在软键盘层之上：v39 网页态会话窗
 * 让焦点后正压在键盘上，坞/能量条/不透明底带盖住下半截键盘；而且
 * NOT_FOCUSABLE 窗收不到 IME insets（会话 ime=0），网页 overlay 的
 * insets 在 HyperOS 上也不报，避让数一直是 0，坞就没骑上去。
 * 学开源 ScreenSaathi：悬浮窗看不见键盘就读无障碍窗口表
 * TYPE_INPUT_METHOD 的 bounds，那是唯一能看见所有窗的位置。
 */
object ImeWatch {
    @Volatile var heightPx = 0
        private set
    /** s113:任一输入法窗存在(含悬浮键盘/语音面板/候选条)就算键盘在场,
     *  让麦判定用它,不再只认贴底>80dp——语音面板变矮不许判成落下抢麦。 */
    @Volatile var anyImeWindow = false
        private set
    val listeners = java.util.concurrent.CopyOnWriteArrayList<(Int) -> Unit>()

    fun update(windows: List<AccessibilityWindowInfo>, screenH: Int) {
        var h = 0; var any = false
        for (w in windows) {
            if (w.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD) continue
            any = true
            val r = Rect(); w.getBoundsInScreen(r)
            // s168键盘窗底在导航栏上方,旧条件bottom>=屏高-4永假。
            // 真高=物理屏底-窗顶(含导航栏截),网页底边才停键盘上沿。
            if (r.height() > 0 && screenH > 0 && r.bottom >= screenH * 85 / 100 &&
                r.top > screenH / 3)
                h = maxOf(h, screenH - r.top)
        }
        val anyChanged = any != anyImeWindow; anyImeWindow = any
        if (h != heightPx || anyChanged) {
            heightPx = h
            RunLog.i("键盘", "IME真高=" + h + "px 窗顶=" + (screenH - h) + "（无障碍窗口表,含导航栏截）")
            for (l in listeners) try { l(h) } catch (ignored: Exception) {}
        }
    }
}
