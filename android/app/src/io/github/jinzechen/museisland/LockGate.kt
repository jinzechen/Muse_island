package io.github.jinzechen.museisland

import android.app.KeyguardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast

/**
 * v50 第六件锁屏闸：单一判定，三入口共用（会话 onShow、守护
 * ACTION_WAKE、岛点开），外加发送队列与选文件。只认真锁屏
 * （KeyguardManager.isDeviceLocked），息屏未锁不误拦。锁着只回
 * 一句人话，不进会话、不拨通话、不开麦、不发队列、不选文件；
 * 正在进行的通话不强挂。解锁后每次入口重新判定，USER_PRESENT
 * 再踢一次队列，不用重启。HIG privacy：锁屏不暴露私人内容、
 * 敏感操作先认证。
 */
object LockGate {
    @Volatile private var lastToastAt = 0L

    fun isLocked(ctx: Context): Boolean = try {
        (ctx.applicationContext.getSystemService(Context.KEYGUARD_SERVICE)
            as? KeyguardManager)?.isDeviceLocked == true
    } catch (e: Exception) { false }

    /** s115可见性谓词:含滑动锁的锁屏界面也算锁屏(岛/光圈不露)。
     *  入口闸isLocked只认真锁不变,两者不混。 */
    fun isKeyguardShowing(ctx: Context): Boolean = try {
        val km = ctx.applicationContext.getSystemService(Context.KEYGUARD_SERVICE)
            as? KeyguardManager
        km?.isKeyguardLocked == true || km?.isDeviceLocked == true
    } catch (e: Exception) { false }

    /** 锁着返回 true 并明说。toast 节流，连点不刷屏。 */
    fun blocked(ctx: Context, where: String): Boolean {
        if (!isLocked(ctx)) return false
        IslandGate.setLockHidden(true, "锁屏闸:" + where) // s137提示与岛不许同屏,先撤岛
        RunLog.i("锁屏", "锁屏闸拦下 | 入口=" + where + "，先解锁再叫助手")
        val now = System.currentTimeMillis()
        if (now - lastToastAt > 2500) {
            lastToastAt = now
            Handler(Looper.getMainLooper()).post {
                try { Toast.makeText(ctx.applicationContext,
                    "先解锁再叫助手", Toast.LENGTH_SHORT).show() }
                catch (ignored: Exception) {}
            }
        }
        return true
    }
}
