package io.github.jinzechen.museisland

import android.app.Application

/**
 * 自定义 Application：只起日志器一件事——RunLog.init 只是开一条
 * 低优先级写线程加装崩溃处理器，包信息和上次退出原因都在后台拼，
 * 不拖冷启。守护、WebView、录音照旧归 ShellService，别往这里搬，
 * Application 一胖每次冷启都付账。
 *
 * 音量键归系统（上游 v38 定：别改系统音量设置），不在这里钉声道/拦键。
 */
class IslandApp : Application() {
    override fun onCreate() {
        super.onCreate()
        RunLog.init(this)
    }
}
