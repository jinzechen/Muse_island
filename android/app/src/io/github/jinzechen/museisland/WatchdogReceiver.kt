package io.github.jinzechen.museisland

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/** 精确闹钟看门狗：守护被系统杀掉后拉回来；用户主动停止则不拉。 */
class WatchdogReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        KeepAlive.scheduleWatchdog(ctx)
        if (!KeepAlive.isEnabled(ctx)) {
            Log.i("IslandWatchdog", "guard disabled by user, skip")
            return
        }
        try {
            KeepAlive.startGuard(ctx, ShellService.ACTION_START)
        } catch (e: Exception) {
            Log.w("IslandWatchdog", "restart guard failed", e)
        }
    }
}
