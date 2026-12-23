package io.github.jinzechen.museisland

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper

/**
 * s136岛自愈对账(与上游私人版同规矩,通用版不写安全设置):
 * 进程被杀/任务移除后守护被拉回时,查无障碍绑没绑、岛窗在不在实物上;
 * 绑着但窗不在就重挂三窗,锁屏期间不复活(s115),解锁那轮补。
 * 无障碍没绑上时进程内补不了名单,明说等系统重绑或使用者去设置里开。
 */
object SelfHeal {
    private val main = Handler(Looper.getMainLooper())
    private var screenReceiverOn = false
    private var lastLine = ""

    fun registerScreenWatch(ctx: Context) {
        if (screenReceiverOn) return
        screenReceiverOn = true
        val app = ctx.applicationContext
        val r = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                ensureAll(app, if (i.action == Intent.ACTION_USER_PRESENT) "解锁" else "亮屏")
            }
        }
        try {
            app.registerReceiver(r, IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON); addAction(Intent.ACTION_USER_PRESENT)
            })
        } catch (e: Exception) { screenReceiverOn = false }
    }

    fun ensureAll(ctx: Context, why: String) {
        main.post {
            registerScreenWatch(ctx)
            if (!KeepAlive.isEnabled(ctx)) return@post
            val a11yBound = IslandAccessibilityService.instance != null
            val attached = IslandGate.islandAttached()
            // 助理三键只读对账（与 ShellService 对账同口径：识别键空
            // 不算分叉）。没启用过对账就明说未启用，不在这里写设置。
            val assistantLine = try {
                val cr = ctx.contentResolver
                val plan = AssistantReclaim.plan(
                    android.provider.Settings.Secure.getString(
                        cr, AssistantReclaim.KEY_ASSISTANT),
                    android.provider.Settings.Secure.getString(
                        cr, AssistantReclaim.KEY_VOICE),
                    recognition = android.provider.Settings.Secure.getString(
                        cr, AssistantReclaim.KEY_RECOGNITION))
                when {
                    plan.action == AssistantReclaim.Action.NONE -> "助理三键=自己"
                    AppPrefs.assistantGuardEnabled(ctx) ->
                        "助理三键=分叉(" + plan.diverged.joinToString(",") + ")"
                    else -> "助理三键=未启用"
                }
            } catch (e: Exception) { "助理三键=读不到" }
            val line = "无障碍绑上=" + a11yBound + " 岛窗=" + attached +
                " " + assistantLine
            when {
                a11yBound && attached -> {
                    if (line != lastLine) {
                        lastLine = line
                        RunLog.i("系统", "自检(" + why + ")都齐 | " + line)
                    }
                }
                a11yBound && !attached -> {
                    if (IslandGate.lockHidden || LockGate.isKeyguardShowing(ctx)) {
                        RunLog.i("锁屏", "自检发现岛窗不在但锁着,不重挂(" + why + ")")
                        return@post
                    }
                    RunLog.w("系统", "自检(" + why + ")无障碍绑着但岛窗不在,重挂三窗 | " +
                        IslandGate.windowState())
                    IslandGate.reshow("自检:" + why)
                }
                else -> RunLog.w("系统", "自检(" + why + ")无障碍没绑上,进程内补不了名单," +
                    "等系统重绑或去设置里开无障碍 | " + line)
            }
        }
    }
}
