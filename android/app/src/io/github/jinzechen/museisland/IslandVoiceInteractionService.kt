package io.github.jinzechen.museisland

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.provider.Settings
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

    override fun onShowSessionFailed(args: Bundle) {
        super.onShowSessionFailed(args)
        RunLog.w("唤醒", "系统回报 onShowSessionFailed，长按页没起来")
        WakeRouter.onShowFailed(this)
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
        fun showAssistant(): Boolean { val i = instance ?: return false; WakeRouter.wake(i, "showAssistant"); return true }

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
                RunLog.w("唤醒", "showSession 被系统打回 | " + e.javaClass.simpleName + ": " + (e.message ?: ""))
                false
            }
        }
    }
}

/** s148:唤醒收口。尝试→等 onShow 回执→失败修复重绑→重试→可见兜底。
 *  根因:装机清助理键后只写回字符串,系统不认当前助理,showSession
 *  系统侧抛错被静默吞。开关只管进页后是否自动通话,不管能不能进页。 */
object WakeRouter {
    private val h = Handler(Looper.getMainLooper())
    @Volatile private var pendingAt = 0L
    @Volatile private var repairing = false

    fun wake(ctx: Context, why: String) {
        if (LockGate.blocked(ctx, "WakeRouter:" + why)) return
        pendingAt = System.currentTimeMillis()
        RunLog.i("唤醒", "WakeRouter 尝试跳长按页 | 入口=" + why +
            " 自动通话=" + AppPrefs.autoCall(ctx) +
            " isActive=" + VoiceInteractionService.isActiveService(ctx,
                ComponentName(ctx, IslandVoiceInteractionService::class.java)))
        val ok = IslandVoiceInteractionService.showAssistantDirect()
        h.postDelayed({ checkAck(ctx, why, 1, ok) }, 900)
    }

    private fun checkAck(ctx: Context, why: String, round: Int, called: Boolean) {
        if (AssistantSession.lastShownAt >= pendingAt) {
            RunLog.i("唤醒", "WakeRouter 长按页真起来了 | 入口=" + why + " 第" + round + "轮")
            return
        }
        RunLog.w("唤醒", "WakeRouter 第" + round + "轮没等到 onShow 回执 | 入口=" + why +
            " showSession调用=" + called)
        if (round == 1) {
            repairBinding(ctx, "唤醒失败修复") {
                pendingAt = System.currentTimeMillis()
                val ok = IslandVoiceInteractionService.showAssistantDirect()
                h.postDelayed({ checkAck(ctx, why, 2, ok) }, 900)
            }
        } else fallback(ctx, why)
    }

    fun onShowFailed(ctx: Context) {
        // 系统明说失败:不等回执超时,立刻走修复重试(只一轮,防循环)
        if (System.currentTimeMillis() - pendingAt > 3000) return
        h.removeCallbacksAndMessages(null)
        repairBinding(ctx, "onShowSessionFailed修复") {
            pendingAt = System.currentTimeMillis()
            val ok = IslandVoiceInteractionService.showAssistantDirect()
            h.postDelayed({ checkAck(ctx, "show-failed", 2, ok) }, 900)
        }
    }

    /** 修复重绑:两键先清、间隔后按 voice→assistant 写回,让系统重读认账。 */
    fun repairBinding(ctx: Context, why: String, done: (() -> Unit)? = null) {
        if (repairing) { done?.invoke(); return }
        repairing = true
        val me = "io.github.jinzechen.museisland/io.github.jinzechen.museisland.IslandVoiceInteractionService"
        try {
            Settings.Secure.putString(ctx.contentResolver, "voice_interaction_service", null)
            Settings.Secure.putString(ctx.contentResolver, "assistant", null)
        } catch (e: Exception) { RunLog.w("唤醒", "修复重绑清键失败 | " + e.message) }
        RunLog.w("唤醒", "修复重绑助理绑定 | 原因=" + why)
        h.postDelayed({
            try {
                Settings.Secure.putString(ctx.contentResolver, "voice_interaction_service", me)
                Settings.Secure.putString(ctx.contentResolver, "assistant", me)
            } catch (e: Exception) { RunLog.w("唤醒", "修复重绑写回失败 | " + e.message) }
            h.postDelayed({
                repairing = false
                RunLog.i("唤醒", "修复重绑完成 | isActive=" +
                    VoiceInteractionService.isActiveService(ctx, ComponentName(ctx, IslandVoiceInteractionService::class.java)))
                done?.invoke()
            }, 700)
        }, 400)
    }

    private fun fallback(ctx: Context, why: String) {
        RunLog.w("唤醒", "WakeRouter 两轮都没起来,开可见兜底页 | 入口=" + why)
        try {
            ctx.startActivity(Intent(ctx, AssistTrampolineActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra("wake_fallback", true))
        } catch (e: Exception) { RunLog.w("唤醒", "兜底页也开不了 | " + e.message) }
    }
}
