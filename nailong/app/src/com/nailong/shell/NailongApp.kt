package com.nailong.shell

import android.app.Application

/** 只起日志。音量键归系统（2026-12-22 用户定），不在这里钉声道/拦键。 */
class NailongApp : Application() {
    override fun onCreate() { super.onCreate(); RunLog.init(this) }
}
