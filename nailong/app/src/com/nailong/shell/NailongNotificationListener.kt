package com.nailong.shell

import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log

/** 奶龙通知使用权：感知通知（只记包名/标题摘要到日志，不外传）。 */
class NailongNotificationListener : NotificationListenerService() {
    override fun onListenerConnected() {
        Log.i(TAG, "奶龙通知使用权已开启")
        KeepAlive.startGuard(this, ShellService.ACTION_START)
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        KeepAlive.ensureGuard(this, "通知")
        if (sbn != null) Log.i(TAG, "notif from " + sbn.packageName)
    }

    private companion object {
        const val TAG = "NailongNotif"
    }
}
