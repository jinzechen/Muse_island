package io.github.jinzechen.museisland

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build

/**
 * 岛的状态仓库：官方页面读到的状态文字、通话在不在、字幕到哪了，都放这里，
 * 自绘岛和长按页读同一份。显示只有自绘 overlay 一处。
 *
 * 上游还有一份厂商焦点通知（系统超级岛）构造器，靠白名单和系统插件的私有
 * extras，普通安装拿不到那个资格，开源版整份删了，不留半截死代码。
 */
class IslandState private constructor() {
    companion object {
        const val CHANNEL_ID = "museisland_status"
        const val NOTIF_ID = 1001
        const val FGS_ID = 1002

        /** 普通前台服务通知（不上岛）：只留圆形自绘岛一个显示。 */
        @JvmStatic
        fun buildPlain(ctx: Context): Notification {
            ensureChannel(ctx)
            val b = if (Build.VERSION.SDK_INT >= 26)
                Notification.Builder(ctx, CHANNEL_ID) else Notification.Builder(ctx)
            return b.setSmallIcon(android.R.drawable.ic_btn_speak_now)
                    .setContentTitle("Muse Island")
                    .setContentText("守护中")
                    .setOngoing(true).setOnlyAlertOnce(true)
                    .setVisibility(Notification.VISIBILITY_SECRET) // s115锁屏不露守护通知
                    .setShowWhen(false).build()
        }

        @JvmStatic
        fun ensureChannel(ctx: Context) {
            if (Build.VERSION.SDK_INT < 26) return
            val nm = ctx.getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                val ch = NotificationChannel(
                        CHANNEL_ID, "Muse Island 状态", NotificationManager.IMPORTANCE_LOW)
                ch.description = "灵动岛和守护服务的状态"
                ch.setShowBadge(false)
                nm.createNotificationChannel(ch)
            }
        }

        @JvmField
        @Volatile
        var curState: String = "Muse" // 官网直读前不自造状态词

        @JvmField
        @Volatile
        var curDialogue: String = "Muse"

        @JvmField
        @Volatile
        var officialState: String = ""

        @JvmField
        @Volatile
        var officialDialogue: String = ""

        // 官网直读:有它就以它为准,本地词不覆盖;仅长按通话中临时优先。
        @JvmField
        @Volatile
        var officialText: String = ""
        @Volatile var pageAvSha: String = "" // 页面当前视频字节SHA-256,岛按身份跟播
        @Volatile var pageAvPhaseMs: Int = 0
        @Volatile var pageAvAtMs: Long = 0

        @JvmField
        @Volatile
        var officialAt: Long = 0

        @JvmField
        @Volatile
        var callPriority: Boolean = false

        @JvmField
        @Volatile
        var inCallNow: Boolean = false

        @JvmField
        @Volatile
        var callPriorityAt: Long = 0

        @JvmField
        @Volatile
        var lastNotifyAt: Long = 0

        @JvmField
        @Volatile
        var officialListener: Runnable? = null

        @JvmStatic
        fun hasOfficial(): Boolean {
            return officialText.isNotEmpty()
        }

        /** 官网真实状态上岛,text 原样。图案走 AvatarSource,不从这里过。 */
        @JvmStatic
        fun postOfficial(ctx: Context, text: String?) {
            // 通话优先最多30秒，过期自动恢复官网文字（防卡死"听你说话"）
            if (callPriority && callPriorityAt > 0 &&
                    System.currentTimeMillis() - callPriorityAt > 30000) callPriority = false
            if (!text.isNullOrEmpty()) {
                // 时间戳记这个值第一次出现，不是最后一次被读到：轮询把同一句
                // 旧话再读一遍、或通话结束 restoreOfficial 把旧值重发一遍，
                // 都不许让它看起来新鲜（岛挂旧状态 70 分钟的根子之一）
                if (text != officialText || officialAt == 0L)
                    officialAt = System.currentTimeMillis()
                officialText = text; officialState = text; officialDialogue = text
                if (!callPriority) { curState = text; curDialogue = text }
            }
            lastNotifyAt = System.currentTimeMillis()
            officialListener?.run() // 唯一显示：圆形自绘岛刷新；系统超级岛停发
        }

        /**
         * 状态连续读不到、或陈旧到要重载时把旧值真清掉。以前空状态静默
         * 跳过，旧值就一直挂在岛上；清完岛回常态「助手」，新值来了再上。
         */
        @JvmStatic
        fun clearOfficial(why: String) {
            if (officialText.isEmpty()) return
            RunLog.i("岛", "清掉旧的官网状态「" + officialText.take(26) + "」，岛回常态 | " + why)
            officialText = ""; officialState = ""; officialDialogue = ""
            officialAt = 0; curState = "Muse"; curDialogue = "Muse"
            officialListener?.run()
        }

        // 岛字幕(用户:汇报时岛往下来,说的话生成文字)。
        // 文字只在内存,一条消息一个id原地长大;岛读 pager 的当前卡。
        @JvmField val captionPager = CaptionPager()
        @JvmField @Volatile var captionAt: Long = 0
        @JvmField @Volatile var captionSpeakingAt: Long = 0
        @JvmField @Volatile var lastCaptionText: String = "" // 长按页卡片读同一份真文字
        @JvmField @Volatile var lastCaptionId: String = ""
        @JvmField @Volatile var lastCaptionFilesId: String = "" // s144 网页文件清单
        @JvmField @Volatile var lastCaptionFilesJson: String = "[]"
        // s192:文件清单按消息id存表,单槽会被后来的消息顶掉,md卡消失/点不动
        @JvmField val captionFilesById = java.util.Collections.synchronizedMap(
            object : LinkedHashMap<String, String>() {
                override fun removeEldestEntry(e: MutableMap.MutableEntry<String, String>) = size > 20
            })

        @JvmStatic
        fun postCaption(id: String, text: String, speaking: Boolean) {
            val now = System.currentTimeMillis()
            if (speaking) captionSpeakingAt = now
            val changed = synchronized(captionPager) { captionPager.submit(id, text, now) }
            lastCaptionText = text; lastCaptionId = id
            if (changed) { captionAt = now; officialListener?.run() }
        }

        @JvmStatic
        fun postCaptionFiles(id: String, json: String) {
            lastCaptionFilesId = id; lastCaptionFilesJson = json
            captionFilesById[id] = json
        }

        /** 通话结束恢复官网真实状态+帧。 */
        @JvmStatic
        fun restoreOfficial(ctx: Context) {
            callPriority = false
            if (hasOfficial()) postOfficial(ctx, officialText)
            else refreshFrame(ctx)
        }

        @JvmStatic
        fun postStatus(ctx: Context, state: String) {
            postStatus(ctx, state, curDialogue)
        }

        @JvmStatic
        fun postStatus(ctx: Context, state: String, dialogue: String?) {
            postStatus(ctx, state, dialogue, false)
        }

        @JvmField
        @Volatile
        var voiceUntil: Long = 0

        @JvmStatic
        fun postStatus(ctx: Context, state: String, dialogue: String?, floatIt: Boolean) {
            postStatus(ctx, state, dialogue, floatIt, false)
        }

        /** 官网状态同步专用：强制覆盖，绝不被通话守护挡掉（旧bug：状态卡死思考中）。 */
        @JvmStatic
        fun postStatusForce(ctx: Context, state: String, dialogue: String?) {
            postStatus(ctx, state, dialogue, false, true) // 官网状态进收起药丸,不浮岛挡屏(实测浮岛常驻展开)
        }

        @JvmStatic
        fun postStatus(ctx: Context, state: String, dialogue: String?, floatIt: Boolean, force: Boolean) {
            // 官网直读已接通：本地词（听你说话/说话中/思考中…）不覆盖官网，
            // 只有长按通话中（callPriority）或显式force（分析窗口结果）才临时上岛
            if (hasOfficial() && !force && !callPriority) { refreshFrame(ctx); return }
            // 用户要求：岛上只同步官网真实状态，不要录音守护/看着窗口
            if (!force && (state.contains("守护") || state.contains("看着窗口") || state.contains("分析窗口") || state.contains("当前窗口"))) { refreshFrame(ctx); return }
            val voice = state.contains("听") || state.contains("思考") || state.contains("说话") || state.contains("分析")
            if (force) { voiceUntil = System.currentTimeMillis() + 90000; officialState = state; if (!dialogue.isNullOrEmpty()) officialDialogue = dialogue } // 工作状态保持90s不被盖
            else if (voice) voiceUntil = System.currentTimeMillis() + 8000
            else if (System.currentTimeMillis() < voiceUntil && !floatIt
                    && (state.contains("守护") || state.contains("窗口") || state.contains("看着"))) {
                refreshFrame(ctx); return // 仅守护/看窗口不盖通话；工作状态照常同步
            }
            curState = state; if (!dialogue.isNullOrEmpty()) curDialogue = dialogue
            android.util.Log.i("IslandIsland", "statusLen=" + curState.length + " dialogueLen=" + curDialogue.length)
            officialListener?.run()
        }

        @JvmField
        @Volatile
        var lastFreshAt: Long = 0

        @JvmField
        @Volatile
        var freshSeed: Int = 0

        /** 动画帧刷新：只换图；每10秒取消重发一次防岛超时隐藏(真因)。 */
        @JvmStatic
        fun refreshFrame(ctx: Context) {
            lastNotifyAt = System.currentTimeMillis()
            officialListener?.run()
        }
    }
}
