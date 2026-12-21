package io.github.jinzechen.museisland

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** 开机自启 + 排看门狗；用户主动停止过则不自启。 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val a = intent.action
        if (Intent.ACTION_BOOT_COMPLETED == a
            || Intent.ACTION_MY_PACKAGE_REPLACED == a
        ) {
            KeepAlive.scheduleWatchdog(ctx)
            if (KeepAlive.isEnabled(ctx)) {
                try {
                    KeepAlive.startGuard(ctx, ShellService.ACTION_START)
                } catch (ignored: Exception) {
                    // 开机时前台服务可能被系统限制，看门狗闹钟会再拉
                }
            }
        }
    }
}
