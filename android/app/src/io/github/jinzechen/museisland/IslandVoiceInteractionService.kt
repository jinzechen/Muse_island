package io.github.jinzechen.museisland

import android.os.Bundle
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.util.Log

/**
 * 助手的默认数字助理入口（走系统正规的助理角色路线，不硬拦截按键）。
 * 用户在系统设置里把助手选为默认数字助理后，长按电源键由系统分发到
 * AssistantSessionService 的会话，唤醒助手进语音通话状态机。
 * 注意：默认助理只能有一个，和系统自带助理只能留一个，使用者自己选。
 */
class IslandVoiceInteractionService : VoiceInteractionService() {
    override fun onReady() {
        super.onReady()
        instance = this
        KeepAlive.ensureGuard(this, "助理就绪")
        Log.i(TAG, "助手已成为默认数字助理，电源键长按将唤醒助手")
        // 系统唤醒动效(Android 16+ setInvocationEffectEnabled,API 36):
        // 编译目标是 34,反射安全调用,HyperOS 给不给挤压动效看这行日志。
        // 不给也不仿真缩放底下 App,长按页自绘边缘光照常。
        try {
            val m = javaClass.getMethod("setInvocationEffectEnabled",
                java.lang.Boolean.TYPE)
            val r = m.invoke(this, true)
            Log.i(TAG, "setInvocationEffectEnabled(true) invoked, return=" + r)
        } catch (e: NoSuchMethodException) {
            Log.i(TAG, "setInvocationEffectEnabled not present on this system")
        } catch (e: Exception) {
            Log.w(TAG, "setInvocationEffectEnabled failed: " +
                (e.cause?.toString() ?: e.toString()))
        }
    }

    override fun onShutdown() {
        Log.i(TAG, "助手助理角色被切走")
        instance = null
        super.onShutdown()
    }

    companion object {
        private const val TAG = "IslandAssistant"

        @JvmField
        @Volatile
        var instance: IslandVoiceInteractionService? = null

        /** 长按电源键：把助手本人会话页调出来（本人+对话+状态+按钮），不跳APP。 */
        /** 上一轮截图被系统剥了就改走透明跳板拿焦点(见 AssistTrampolineActivity)。 */
        @JvmStatic
        fun showAssistant(): Boolean {
            val i = instance
            if (i != null && LockGate.blocked(i, "showSession")) return true // 已拦下，别让调用方走兜底绕过去
            if (i != null && AssistCapture.screenshotStripped) {
                try {
                    val t = android.content.Intent(i, AssistTrampolineActivity::class.java)
                        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                    i.startActivity(t)
                    Log.i(TAG, "screenshot was stripped last round, via trampoline")
                    return true
                } catch (e: Exception) { Log.w(TAG, "trampoline start failed, direct", e) }
            }
            return showAssistantDirect()
        }

        @JvmStatic
        fun showAssistantDirect(): Boolean {
            val i = instance
            if (i == null) {
                Log.w(TAG, "showSession: assistant not bound")
                return false
            }
            // 已显示也再showSession拉到前台，绝不因stale标志长按没反应
            return try {
                // 256 = API 37 的 SHOW_WITH_ASSIST_STRUCTURE_SCREEN_CONTENT，
                // 编译目标 34 没这个常量，写字面量（控件树假设一）
                val flags = VoiceInteractionSession.SHOW_WITH_ASSIST or
                    VoiceInteractionSession.SHOW_WITH_SCREENSHOT or 256
                TreeDiag.snapshotBeforeShow("wake")
                TreeDiag.lastShowFlags = flags
                TreeDiag.lastShowAt = System.currentTimeMillis()
                i.showSession(Bundle(), flags)
                Log.i(TAG, "showSession museisland person flags=" + flags)
                true
            } catch (e: Exception) {
                Log.e(TAG, "showSession failed", e)
                false
            }
        }
    }
}
