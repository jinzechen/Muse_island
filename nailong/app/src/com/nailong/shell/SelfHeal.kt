package com.nailong.shell

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.provider.Settings

/**
 * 进程内自检自修（六问题修复第 2+4 问）。
 *
 * 今晚的时序：锁屏清理 FORCE STOP，进程和无障碍一起没；长按把进程
 * 拉回来，守护和网页壳回来了，可没有任何代码负责把无障碍和岛补
 * 回来，状态机还说 ISLAND。这一份就是缺的那个人：查实物、缺什么
 * 补什么、补不了明说缺什么。进程死了它也跑不了，那一层归看门狗
 * 模块（module-watchdog），这里不冒充。
 *
 * 名单规矩在 [AccessibilityList]，冷却在 [RestoreGate]，都是纯函数
 * 带桩测。写不进设置（App 版没授 WRITE_SECURE_SETTINGS 的可能很大）
 * 就把这件事量出来记进日志，绝不假装写了。App 里不 exec su，root
 * 的活儿全归模块脚本。
 *
 * 23:16 实锤：HyperOS 不给第三方应用读 enabled_accessibility_
 * services 这个 key，同一张表里 assistant 读得到、写安全设置
 * 权限也在，唯独这条回来是空，写下去系统也不认。所以名单读
 * 不到时进程内一律不写（硬闸在 [AccessibilityList.plan]），
 * 自检行里也明说「名单=读不到」，不再拿 false 冒充「名单里
 * 没有我」。修名单这件事实际归 root 看门狗，它读得到原文。
 */
data class SystemHealth(
    val guardRunning: Boolean,
    val a11yListed: Boolean,
    val listTrustworthy: Boolean,
    val a11yBound: Boolean,
    val islandAttached: Boolean,
    val assistantMine: Boolean,
    val canWriteSecure: Boolean
) {
    fun line(): String = "守护=" + guardRunning +
        " 名单=" + (if (listTrustworthy) a11yListed.toString() else "读不到") +
        " 无障碍绑上=" + a11yBound + " 岛窗=" + islandAttached +
        " 助理是自己=" + assistantMine + " 能写安全设置=" + canWriteSecure
}

object SelfHeal {
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var lastRestoreAt = 0L
    @Volatile private var holdUntil = 0L
    @Volatile private var lastRebindAt = 0L
    @Volatile private var lastFixAt = 0L
    @Volatile private var screenReceiverOn = false
    @Volatile private var lastHealthLine = ""
    @Volatile private var lastGateLogAt = 0L
    @Volatile private var lastGateReason = ""

    /**
     * 读名单，失败和空分开记。旧版 catch 完一律 null，日志里全是
     * 「空」，23:16 那次到底是抛异常还是真回来 null，谁也说不清。
     * key 是 ENABLED_ACCESSIBILITY_SERVICES，走应用自己的
     * ContentResolver，也就是应用所在的 user 0，跟看门狗的
     * settings get --user 0 是同一张表同一条，差别只在身份。
     */
    private data class ListRead(val value: String?, val failed: Boolean, val error: String = "") {
        fun describe(): String = when {
            failed -> "读失败(" + error + ")"
            value == null -> "null"
            value.isEmpty() -> "空字符串"
            else -> value
        }
    }

    private fun readList(ctx: Context): ListRead = try {
        ListRead(Settings.Secure.getString(ctx.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES), false)
    } catch (e: Exception) {
        ListRead(null, true, e.javaClass.simpleName + ": " + e.message)
    }

    fun probe(ctx: Context): SystemHealth {
        val cr = ctx.contentResolver
        val read = readList(ctx)
        val enabled = try {
            Settings.Secure.getInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 0)
        } catch (e: Exception) { 0 }
        val snap = GuardState.snapshot
        return SystemHealth(
            guardRunning = snap?.running == true,
            a11yListed = AccessibilityList.containsMe(read.value) && enabled == 1,
            listTrustworthy = AccessibilityList.trustworthy(read.value, read.failed),
            a11yBound = NailongAccessibilityService.instance != null,
            islandAttached = IslandGate.islandAttached(),
            // 两个都指奶龙才算助理是自己。旧版只看 assistant，
            // voice_interaction_service 分叉到小爱时自检还报 true
            assistantMine = try {
                // s252 与对账同口径：三键无分叉才算助理是自己
                // （识别键空不算分叉，见 AssistantReclaim.plan）
                AssistantReclaim.plan(
                    Settings.Secure.getString(cr, AssistantReclaim.KEY_ASSISTANT),
                    Settings.Secure.getString(cr, AssistantReclaim.KEY_VOICE),
                    recognition = Settings.Secure.getString(
                        cr, AssistantReclaim.KEY_RECOGNITION)
                ).action == AssistantReclaim.Action.NONE
            } catch (e: Exception) { false },
            canWriteSecure = ctx.checkSelfPermission(
                android.Manifest.permission.WRITE_SECURE_SETTINGS) ==
                PackageManager.PERMISSION_GRANTED)
    }

    /** 亮屏和解锁都查一遍岛窗（HyperGesture 的 SCREEN_ON_REPAIR 思路）。 */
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

    /**
     * 缺什么补什么，补完回报还缺什么。查本身便宜，随便调；修的动作
     * 有冷却，节流记在真动手之后，不把空跑记成跑过。
     */
    fun ensureAll(ctx: Context, why: String, done: (SystemHealth) -> Unit = {}) {
        main.post {
            registerScreenWatch(ctx)
            if (!KeepAlive.isEnabled(ctx)) { done(probe(ctx)); return@post }
            val h = probe(ctx)
            if (h.a11yBound && h.islandAttached) {
                if (h.line() != lastHealthLine) {
                    lastHealthLine = h.line()
                    RunLog.i("系统", "自检(" + why + ")都齐 | " + h.line())
                }
                done(h); return@post
            }
            RunLog.w("系统", "自检(" + why + ")发现缺东西 | " + h.line() +
                " 岛=" + IslandGate.windowState())
            when {
                h.a11yBound && !h.islandAttached -> {
                    // s115锁屏期间不reshow,解锁USER_PRESENT那轮自然补
                    if (IslandGate.lockHidden || LockGate.isKeyguardShowing(ctx)) {
                        RunLog.i("锁屏", "自检发现岛窗不在但锁着,不重挂(" + why + ")")
                        done(h); return@post
                    }
                    RunLog.i("系统", "无障碍绑着但岛窗不在，我重挂岛窗")
                    IslandGate.reshow("自检:" + why)
                    main.postDelayed({ done(probe(ctx)) }, 400)
                }
                !h.canWriteSecure -> {
                    // 地基实话：查得出、修不了。看门狗模块或 pm grant 才能补
                    RunLog.w("系统", "无障碍不在，我也没被授写安全设置的权限，" +
                        "进程内补不了名单。看门狗模块装上能补，或者 root 授一句 " +
                        "pm grant com.nailong.shell android.permission.WRITE_SECURE_SETTINGS")
                    done(h)
                }
                else -> fixList(ctx, why, h, done)
            }
        }
    }

    private fun fixList(ctx: Context, why: String, h: SystemHealth,
                        done: (SystemHealth) -> Unit) {
        val now = System.currentTimeMillis()
        when (RestoreGate.decide(now, lastRestoreAt, holdUntil)) {
            RestoreGate.Verdict.WAIT -> {
                RunLog.w("系统", "无障碍刚写回又被摘，我停手中，不跟系统打架 | 还停 " +
                    (holdUntil - now) / 1000 + " 秒")
                done(h); return
            }
            RestoreGate.Verdict.HOLD_OFF -> {
                holdUntil = now + RestoreGate.HOLD_OFF_MS
                RunLog.w("系统", "无障碍写回一分钟内又被摘，我停手十分钟，" +
                    "这多半是系统或你在明确拒绝，我不打架")
                done(h); return
            }
            RestoreGate.Verdict.RESTORE -> {}
        }
        val read = readList(ctx)
        val plan = AccessibilityList.plan(read.value, read.failed)
        if (plan.action == AccessibilityList.Action.NO_WRITE) {
            // 硬闸：原文不可信就一个字都不写，enabled 也不碰。
            // 状态 tick 十秒一轮，这行只在理由变了或隔了十分钟才记，
            // 不然日志会被同一句话淹掉。修名单等 root 看门狗那一层。
            if (plan.reason != lastGateReason || now - lastGateLogAt >= 600_000L) {
                lastGateReason = plan.reason; lastGateLogAt = now
                RunLog.w("系统", "无障碍名单我不写(" + why + ")：" + plan.reason +
                    " | 读到=[" + read.describe() + "]。看门狗 45 秒一轮会修")
            }
            done(h); return
        }
        // 写之前把原文记进日志：闯了祸要能从日志里把原名单拼回来
        RunLog.i("系统", "修无障碍名单前原文=[" + read.describe() + "]")
        try {
            Settings.Secure.putInt(ctx.contentResolver,
                Settings.Secure.ACCESSIBILITY_ENABLED, 1)
        } catch (e: Exception) { RunLog.w("系统", "accessibility_enabled 没写成：" + e.message) }
        if (plan.action == AccessibilityList.Action.MERGE) {
            // 名单可信且没有咱们：合并补上，别家一个字节不动
            if (writeList(ctx, plan.value!!)) {
                lastRestoreAt = now; lastFixAt = now
                RunLog.i("系统", "无障碍名单补回自己了(" + why + ")，别家条目没动，等系统绑回来")
                main.postDelayed({ afterFix(ctx, why, done) }, 1200)
            } else {
                // 回读对不上就是系统没认，停手十分钟，不每十秒再写一遍
                holdUntil = now + RestoreGate.HOLD_OFF_MS
                RunLog.w("系统", "名单写后回读不一致，我停手十分钟，这层交给看门狗")
                done(probe(ctx))
            }
        } else if (!h.a11yBound && RestoreGate.rebindAllowed(now, lastRebindAt)) {
            // 名单有但没绑上：同样的值再写一遍系统多半不当回事，只动
            // 自己那条摘下再挂上，中间隔 500ms，别家全程都在。两跳的
            // 值都从验过真的原文算，第二跳不复读——复读到假空再合并
            // 就会写成只有奶龙一条，正是 23:16 那个坑。
            val rb = AccessibilityList.rebind(read.value, read.failed)
            if (rb == null) { done(h); return }
            lastRebindAt = now; lastRestoreAt = now; lastFixAt = now
            RunLog.i("系统", "名单里有我但服务没绑上，我只把自己那条摘下再挂上")
            if (!writeList(ctx, rb.remove)) {
                // 摘那一跳回读对不上：说不清系统到底认没认，唯一安全的
                // 动作是把验过真的原文写回去一次，然后停手。晾着不管，
                // 万一摘成了奶龙就真从名单里没了。
                holdUntil = now + RestoreGate.HOLD_OFF_MS
                val back = writeList(ctx, rb.restore)
                RunLog.w("系统", "重绑摘条回读不一致，我把原文写回去" +
                    (if (back) "了" else "也没被认") + "，停手十分钟")
                done(probe(ctx)); return
            }
            main.postDelayed({
                if (!writeList(ctx, rb.restore)) {
                    holdUntil = System.currentTimeMillis() + RestoreGate.HOLD_OFF_MS
                    RunLog.w("系统", "重绑挂回原文回读不一致，我停手十分钟，看门狗会接着修")
                }
                main.postDelayed({ afterFix(ctx, why, done) }, 1200)
            }, 500)
        } else {
            RunLog.i("系统", "名单没问题，重绑还在冷却里，我等系统自己绑")
            done(h)
        }
    }

    /** 写下去再回读，一字不差才算系统认了。putString 的返回值也看，旧版扔了。 */
    private fun writeList(ctx: Context, value: String): Boolean {
        val cr = ctx.contentResolver
        return try {
            val accepted = Settings.Secure.putString(cr,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, value)
            val back = readList(ctx)
            if (!accepted || !AccessibilityList.verify(value, back.value, back.failed)) {
                RunLog.w("系统", "名单写了但系统没认 | putString=" + accepted +
                    " 写=[" + value + "] 回读=[" + back.describe() + "]")
                false
            } else true
        } catch (e: Exception) {
            RunLog.w("系统", "名单没写成：" + e.javaClass.simpleName + " " + e.message)
            false
        }
    }

    private fun afterFix(ctx: Context, why: String, done: (SystemHealth) -> Unit) {
        val h = probe(ctx)
        if (h.a11yBound && !h.islandAttached &&
            !IslandGate.lockHidden && !LockGate.isKeyguardShowing(ctx))
            IslandGate.reshow("自检修完:" + why)
        RunLog.i("系统", "自检(" + why + ")修完复查 | " + h.line() +
            if (h.a11yBound) "" else "（系统还没绑回来，下一轮自检接着看，不装好了）")
        done(probe(ctx))
    }
}
