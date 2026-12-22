package io.github.jinzechen.museisland

/**
 * s129/s130 显示去抖迟滞:状态源频跳(拨号/接通/在听/说话来回切)不许
 * 直接驱动形象显隐/姿态/状态文字闪烁。候选值稳定满 stableMs 才上屏;
 * 同值不重绘由调用方按返回值判等。岛几何不动,只压显示切换。
 */
class StableGate<T>(private val stableMs: Long) {
    private var shown: T? = null
    private var hasShown = false
    private var pending: T? = null
    private var hasPending = false
    private var pendingSince = 0L

    /** 喂入最新候选,返回现在该显示的值。首个值立即上屏。 */
    @Synchronized fun offer(value: T, now: Long): T {
        if (!hasShown) { shown = value; hasShown = true; return value }
        if (value == shown) { hasPending = false; pending = null; return shown!! }
        if (!hasPending || value != pending) {
            pending = value; hasPending = true; pendingSince = now; return shown!!
        }
        if (now - pendingSince >= stableMs) {
            shown = value; hasPending = false; pending = null; return value
        }
        return shown!!
    }

    /** 待切值还需等多久成熟;-1=没有待切。调用方据此预约复查。 */
    @Synchronized fun pendingDelayMs(now: Long): Long =
        if (hasPending) maxOf(0L, stableMs - (now - pendingSince)) else -1L
}

/**
 * 右形象显隐迟滞:通话期(含拨号意图)常驻,出现立即、撤下须 want=false
 * 稳定满 stableMs。瞬时状态抖动不许把右形象撤掉再挂回。
 */
class RightAvatarGate(private val stableMs: Long = 600L) {
    private var shown = false
    private var offSince = 0L

    @Synchronized fun offer(want: Boolean, now: Long): Boolean {
        if (want) { shown = true; offSince = 0L; return true }
        if (!shown) return false
        if (offSince == 0L) { offSince = now; return true }
        if (now - offSince >= stableMs) { shown = false; offSince = 0L; return false }
        return true
    }

    @Synchronized fun pendingDelayMs(now: Long): Long =
        if (shown && offSince > 0L) maxOf(0L, stableMs - (now - offSince)) else -1L
}
