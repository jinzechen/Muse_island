package com.nailong.shell

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.view.View

/**
 * 对视爆笑的接线（判定在 EyeContactPolicy，这里只喂真状态、出声、记日志）。
 *
 * 节拍学 03 逆向里 ANeko 那条「没事就停表」：只在通话且两槽都在场时
 * 跑 60ms 检查，没通话一拍不跑，岛的 update() 负责点火，检查自己发现
 * 通话结束也会停表。熄屏/岛隐身/暂停听时不判定，节拍放慢到 500ms
 * 只看条件回来没有——通话时 CPU 本来就紧，彩蛋不许添乱。60ms 对
 * 180ms 最短对视够密（至少三四拍），查表是纯数组下标，零成本。
 *
 * 声音走 TapSounds 现成路径（媒体声道、不抢焦点），只是指定播爆笑、
 * 音量收着。岛冻结布局一像素不动，这条线只读播放器位置，不碰任何视图。
 */
object EyeContactPrefs {
    // 和 KeepAlive 同一个 prefs 文件，默认开，用户能在设置层关掉
    private const val PREFS = "nailong"
    private const val KEY = "eye_contact_laugh"

    fun enabled(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY, true)

    fun setEnabled(ctx: Context, on: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY, on).apply()
        RunLog.i("按钮", "对视爆笑开关=" + if (on) "开" else "关")
    }
}

class EyeContactLaugh(
    private val ctx: Context,
    private val left: () -> AvatarVideoView?,
    private val right: () -> AvatarVideoView?,
    private val islandHidden: () -> Boolean,
) {
    private val handler = Handler(Looper.getMainLooper())
    private val policy = EyeContactPolicy()
    private var callActive = false
    private var running = false

    private val tick = object : Runnable {
        override fun run() {
            running = false
            if (!FocusNotif.inCallNow) { sync(false); return }   // 通话结束自己停表
            val l = left(); val r = right()
            if (l == null || r == null || r.visibility != View.VISIBLE) return // 两槽不全，update 再点火
            val now = System.currentTimeMillis()
            val screenOn = try {
                (ctx.getSystemService(Context.POWER_SERVICE) as PowerManager).isInteractive
            } catch (e: Exception) { true }
            val hidden = islandHidden()
            val hold = NailongPhase.holdOn
            val event = policy.tick(EyeContactInput(
                nowMs = now,
                enabled = EyeContactPrefs.enabled(ctx),
                screenOn = screenOn,
                islandHidden = hidden,
                holdOn = hold,
                left = l.gazeSample(),
                right = r.gazeSample(),
                micRms = AudioLevels.micRms,
                remoteRms = AudioLevels.remoteRms,
                levelsFresh = AudioLevels.fresh(now),
                micGate = AudioLevels.micGate(),
                micMuted = NailongPhase.micMuted,
            ))
            if (event != null) onEvent(event, now)
            running = true
            // 不判的时候别 60ms 空转，500ms 看一眼条件回来没有就够了
            handler.postDelayed(this, if (screenOn && !hidden && !hold) 60L else 500L)
        }
    }

    /**
     * 岛 update() 每轮调：通话开始/结束记到判定器（头 20 秒、每通次数
     * 都靠这个），两槽在场才点火。通话开始的时刻以岛第一次看见
     * inCallNow 为准，右槽晚一两秒上岛也不把开场静默期往后拖。
     */
    fun sync(inCall: Boolean) {
        if (inCall && !callActive) {
            callActive = true
            policy.onCallStarted(System.currentTimeMillis())
        } else if (!inCall && callActive) {
            callActive = false
            policy.onCallEnded()
            handler.removeCallbacks(tick); running = false
            return
        }
        if (inCall && !running) {
            val r = right()
            if (left() != null && r != null && r.visibility == View.VISIBLE) {
                running = true
                handler.post(tick)
            }
        }
    }

    fun stop() {
        handler.removeCallbacks(tick); running = false
        callActive = false; policy.onCallEnded()
    }

    private fun onEvent(e: EyeContactEvent, now: Long) {
        // 真机验收就靠这两行：笑了记清两边位置，对上没笑也记清被什么拦的。
        // 位置是素材内毫秒，对着 EyeGazeTable 能直接核（左 1625–2542、右 4360–5240）
        val where = "左idle=" + e.leftMs + "ms 右call-glance=" + e.rightMs + "ms 对视连续=" +
            e.contactMs + "ms 安静连续=" + e.quietMs + "ms 这通已笑=" + e.laughCount +
            " mic=" + String.format(java.util.Locale.US, "%.4f", AudioLevels.micRms) +
            " remote=" + String.format(java.util.Locale.US, "%.4f", AudioLevels.remoteRms) +
            " 电平新鲜=" + AudioLevels.fresh(now)
        if (e.laugh) {
            val played = TapSounds.playEyeContactLaugh(ctx)
            if (played) policy.confirmLaugh(now)   // 放失败不白扣次数和冷却
            RunLog.i("通话", "对视爆笑：两只奶龙真的看对眼了 | " + where +
                " 声音=" + if (played) "放了(0.4，没抢焦点)" else "没放成(看上一行，这段不重试)")
        } else {
            val why = when (e.suppress) {
                EyeContactSuppress.DISABLED -> "开关关着"
                EyeContactSuppress.TOO_EARLY -> "还在接通头20秒"
                EyeContactSuppress.COOLDOWN -> "冷却里(75秒)"
                EyeContactSuppress.MAX_REACHED -> "这通已经笑满3次"
                EyeContactSuppress.SPEAKING -> "有人在说话，整段作废不补笑"
                EyeContactSuppress.STALE_LEVELS -> "电平不新鲜，宁可不笑"
                EyeContactSuppress.QUIET_TOO_SHORT -> "安静没够400ms眼睛先错开了"
                null -> "?"
            }
            RunLog.i("通话", "对视爆笑没笑：真对上了，但" + why + " | " + where)
        }
    }
}
