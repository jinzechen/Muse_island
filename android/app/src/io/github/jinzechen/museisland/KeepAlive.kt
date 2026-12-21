package io.github.jinzechen.museisland

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log

/**
 * 保活组合（不靠 root 模块脚本）：前台服务 + 电池白名单引导 +
 * 精确闹钟看门狗 + 开机自启。用户主动停止后看门狗不再拉起。
 */
class KeepAlive private constructor() {
    companion object {
        private const val TAG = "IslandKeepAlive"
        private const val PREFS = "museisland"
        private const val KEY_ENABLED = "guard_enabled"
        private const val WATCHDOG_MS = 15 * 60 * 1000L

        @JvmStatic
        fun setEnabled(ctx: Context, enabled: Boolean) {
            prefs(ctx).edit().putBoolean(KEY_ENABLED, enabled).apply()
        }

        @JvmStatic
        fun isEnabled(ctx: Context): Boolean {
            return prefs(ctx).getBoolean(KEY_ENABLED, false) // 没亲手开过守护就别自启
        }

        private fun prefs(ctx: Context): SharedPreferences {
            return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        }

        @JvmStatic
        fun isBatteryWhitelisted(ctx: Context): Boolean {
            val pm = ctx.getSystemService(PowerManager::class.java)
            return pm != null && pm.isIgnoringBatteryOptimizations(ctx.packageName)
        }

        @JvmStatic
        fun canExactAlarm(ctx: Context): Boolean {
            if (Build.VERSION.SDK_INT < 31) return true
            val am = ctx.getSystemService(AlarmManager::class.java)
            return am != null && am.canScheduleExactAlarms()
        }

        /** 排下一次看门狗闹钟；到点由 WatchdogReceiver 检查并拉起守护。 */
        @JvmStatic
        fun scheduleWatchdog(ctx: Context) {
            val am = ctx.getSystemService(AlarmManager::class.java) ?: return
            val i = Intent(ctx, WatchdogReceiver::class.java)
                .setAction("io.github.jinzechen.museisland.WATCHDOG")
            val pi = PendingIntent.getBroadcast(
                ctx, 7, i,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val at = SystemClock.elapsedRealtime() + WATCHDOG_MS
            try {
                if (canExactAlarm(ctx)) {
                    am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi)
                } else {
                    am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi)
                }
            } catch (e: SecurityException) {
                Log.w(TAG, "watchdog alarm denied", e)
            }
        }

        @Volatile private var lastEnsureAt = 0L
        /**
         * 事件驱动拉起,不轮询:无障碍窗口事件、通知、助理就绪都会路过
         * 这里,守护快照新鲜就什么都不做;进程被划后台杀掉后,系统先把
         * 无障碍/通知监听绑回来,第一个事件就把守护和岛带回来。
         */
        @JvmStatic
        fun ensureGuard(ctx: Context, why: String) {
            val now = System.currentTimeMillis()
            if (now - lastEnsureAt < 20_000) return
            lastEnsureAt = now
            if (!isEnabled(ctx)) return
            val snap = GuardState.snapshot
            if (snap != null && snap.running && now - snap.at < 20_000) return
            RunLog.w("系统", "守护不在了(" + why + "发现的,快照=" +
                (snap?.let { (now - it.at) / 1000 } ?: -1) + "秒前),现在拉回来")
            try { startGuard(ctx, ShellService.ACTION_START) }
            catch (e: Exception) {
                RunLog.w("系统", "直接拉守护被系统拦了(" + e.javaClass.simpleName +
                    "),排 2 秒后的闹钟再拉")
                scheduleRestartSoon(ctx, 2_000)
            }
        }

        /** 划后台/被销毁后几秒内拉回来,不等 15 分钟看门狗。 */
        @JvmStatic
        fun scheduleRestartSoon(ctx: Context, delayMs: Long = 1_500) {
            if (!isEnabled(ctx)) return
            val am = ctx.getSystemService(AlarmManager::class.java) ?: return
            val i = Intent(ctx, WatchdogReceiver::class.java)
                .setAction("io.github.jinzechen.museisland.WATCHDOG")
            val pi = PendingIntent.getBroadcast(ctx, 8, i,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val at = SystemClock.elapsedRealtime() + delayMs
            try {
                if (canExactAlarm(ctx))
                    am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi)
                else am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi)
            } catch (e: Exception) { Log.w(TAG, "restart alarm denied", e) }
        }

        @JvmStatic
        fun startGuard(ctx: Context, action: String?) {
            val i = Intent(ctx, ShellService::class.java).setAction(action)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i)
            else ctx.startService(i)
        }
    }
}
