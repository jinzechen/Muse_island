package io.github.jinzechen.museisland

import android.app.Activity
import android.app.Application
import android.media.AudioManager
import android.os.Bundle

/**
 * 自定义 Application（ ）：之前连 Application 类都没有，
 * 崩溃处理器没地方装、日志没人起头。最轻做法就是这里只起日志器一件事——
 * RunLog.init 只是开一条低优先级写线程加装崩溃处理器，包信息和上次退出
 * 原因都在后台拼，不拖冷启。守护、WebView、录音照旧归 ShellService，
 * 别往这里搬，Application 一胖每次冷启都付账。
 *
 * 0.5.0 第 1 段加了第二件小事：每个 Activity 一出生就把音量键钉到媒体
 * 声道。通话中打开主页、日志、网页，音频模式可能正被 Chromium 顶在
 * 通话态，没这行按音量键弹的就是通话声道的小电话。会话窗和网页悬浮窗
 * 不走 Activity，各自在 AssistantSession 和 WebCapsule 里钉。
 */
class IslandApp : Application() {
    override fun onCreate() {
        super.onCreate()
        RunLog.init(this)
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityCreated(a: Activity, b: Bundle?) {
                a.volumeControlStream = AudioManager.STREAM_MUSIC
            }
            override fun onActivityStarted(a: Activity) {}
            override fun onActivityResumed(a: Activity) {}
            override fun onActivityPaused(a: Activity) {}
            override fun onActivityStopped(a: Activity) {}
            override fun onActivitySaveInstanceState(a: Activity, b: Bundle) {}
            override fun onActivityDestroyed(a: Activity) {}
        })
    }
}
