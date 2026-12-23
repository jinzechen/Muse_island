package com.nailong.shell

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.widget.RemoteViews
import org.json.JSONArray
import org.json.JSONObject

/**
 * HyperOS 焦点通知（超级岛）构造器。
 * 协议依据 2026-12-20 对 MIUISystemUIPlugin.apk 的只读逆向：
 *  - extras 键 miui.focus.param（JSON 字符串）、miui.focus.pics（Bundle of Icon）、
 *    miui.focus.isFocus、miui.focus.pic_ticker 等
 *  - JSON 顶层 param_v2，scene=template_v2，含 param_island{islandProperty,
 *    bigIslandArea, smallIslandArea}、baseInfo、actions、tickerPic、aodPic
 *    （字段名与示例值取自插件 dex 内置示例，如 islandProperty=2）
 * 注意：picInfo.type 的确切枚举、expandedTime 等字段未经真机验证，
 * 首次上岛实测时以 logcat 中 SystemUI 的解析日志为准微调。
 */
class FocusNotif private constructor() {
    companion object {
        const val CHANNEL_ID = "nailong_status"
        const val NOTIF_ID = 1001
        const val FGS_ID = 1002

        /** 普通前台服务通知（不上岛）：只留圆形自绘岛一个显示。 */
        @JvmStatic
        fun buildPlain(ctx: Context): Notification {
            ensureChannel(ctx)
            val b = if (Build.VERSION.SDK_INT >= 26)
                Notification.Builder(ctx, CHANNEL_ID) else Notification.Builder(ctx)
            return b.setSmallIcon(android.R.drawable.ic_btn_speak_now)
                    .setContentTitle("奶龙")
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
                        CHANNEL_ID, "奶龙状态", NotificationManager.IMPORTANCE_LOW)
                ch.description = "奶龙守护状态与超级岛"
                ch.setShowBadge(false)
                nm.createNotificationChannel(ch)
            }
        }

        private var cachedIcon: Bitmap? = null
        private val frames = arrayOfNulls<Bitmap>(6)

        @JvmField
        @Volatile
        var frameIdx: Int = 0

        /** 动态奶龙帧（浮动/缩放/倾斜轮换），岛展开像视频里本人动起来。 */
        @JvmStatic
        fun nailongFrame(ctx: Context): Bitmap? {
            // 岛模板只收 Icon：用与长按页同一套 rig 实时渲染当前帧（呼吸/眨眼/张嘴/视线）
            return try {
                NailongRenderer.islandFrame(ctx, curState)
            } catch (e: Exception) {
                nailongIcon(ctx)
            }
        }

        /** 奶龙本人的形象（assets/nailong_icon.png，由奶龙头像裁切），岛上显示的就是奶龙。 */
        @JvmStatic
        fun nailongIcon(ctx: Context): Bitmap? {
            if (cachedIcon == null) {
                try {
                    ctx.assets.open("nailong_icon.png").use { `in` ->
                        cachedIcon = BitmapFactory.decodeStream(`in`)
                    }
                } catch (e: Exception) {
                    cachedIcon = Bitmap.createBitmap(144, 144, Bitmap.Config.ARGB_8888)
                }
            }
            return cachedIcon
        }

        /** 组装 miui.focus.param JSON（协议 v3 / template_v2）。 */
        @JvmField
        @Volatile
        var floatNext: Boolean = false

        @JvmField
        @Volatile
        var curPic: String = "nailong_icon"

        @JvmStatic
        fun buildParamJson(title: String, content: String, subContent: String): String {
            try {
                val picInfo = JSONObject()
                        .put("type", 3)
                        .put("pic", curPic)
                // 收起岛真因(21:36用户截图):文字原放在bigIslandArea.textInfo兄弟层,
                // 模板只读imageTextInfoLeft/Right内的textInfo,故右半岛空白。
                // 官网状态(content)放右区type2文字(摄像头右侧),左区图+空文字。
                val bigLeft = JSONObject()
                        .put("type", 1)
                        .put("picInfo", picInfo)
                        .put("textInfo", JSONObject().put("title", ""))
                val bigRight = JSONObject()
                        .put("type", 2)
                        .put("textInfo", JSONObject()
                                .put("title", title)
                                .put("content", "")
                                .put("colorTitle", "#FFFFFF")
                                .put("colorTitleDark", "#FFFFFF")
                                .put("colorContent", "#FFFFFF"))
                val bigIsland = JSONObject()
                        .put("imageTextInfoLeft", bigLeft)
                        .put("imageTextInfoRight", bigRight)
                        .put("textInfo", JSONObject()
                                .put("title", title)
                                .put("content", content)
                                .put("colorTitle", "#FFFFFF")
                                .put("colorContent", "#FFFFFF"))
                val smallIsland = JSONObject().put("picInfo", picInfo)
                val paramIsland = JSONObject()
                        .put("islandProperty", 2)
                        .put("expandedTime", 60000)
                        .put("bigIslandArea", bigIsland)
                        .put("smallIslandArea", smallIsland)
                val baseInfo = JSONObject()
                        .put("title", title)
                        .put("content", content)
                        .put("subContent", subContent)
                        .put("picInfo", picInfo)
                        .put("colorSubContent", "#FFFFFF")
                        .put("colorSubContentDark", "#FFFFFF")
                val iconTextInfo = JSONObject()
                        .put("title", title)
                        .put("colorTitle", "#FFFFFF")
                        .put("content", content)
                        .put("islandProperty", 2)
                        .put("expandedTime", 60000)
                        .put("bigIslandArea", bigIsland)
                        .put("smallIslandArea", smallIsland)
                val paramV2 = JSONObject()
                        .put("protocol", 1)
                        .put("business", "nailong_shell")
                        .put("scene", "template_v2")
                        .put("enableFloat", floatNext)
                        .put("updatable", true)
                        .put("reopen", "reopen")
                        .put("islandFirstFloat", floatNext)
                        .put("tickerPic", curPic)
                        .put("tickerPicDark", curPic)
                        .put("aodPic", curPic)
                        .put("aodTitle", title)
                        .put("param_island", paramIsland)
                        .put("baseInfo", baseInfo)
                        .put("iconTextInfo", iconTextInfo)
                        .put("actions", JSONArray()
                                .put(JSONObject().put("type", 2).put("actionTitle", "和奶龙通话")
                                    .put("actionTitleColor", "#FFFFFF").put("actionBgColor", "#3482FF")
                                    .put("actionIntentType", 2).put("actionIntent", "miui.focus.action_1")
                                    .put("actionIcon", curPic))
                                .put(JSONObject().put("type", 2).put("actionTitle", "分析窗口")
                                    .put("actionTitleColor", "#FFFFFF").put("actionBgColor", "#1EFFFFFF")
                                    .put("actionIntentType", 2).put("actionIntent", "miui.focus.action_2")
                                    .put("actionIcon", curPic)))
                return JSONObject().put("param_v2", paramV2).toString()
            } catch (e: Exception) {
                return "{}"
            }
        }

        @JvmStatic
        fun pending(ctx: Context, act: String, code: Int): PendingIntent {
            val i = Intent(ctx, ShellService::class.java).setAction(act)
            return PendingIntent.getService(ctx, code, i,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        }

        private fun action(ctx: Context, act: String, label: String, code: Int): Notification.Action {
            val i = Intent(ctx, ShellService::class.java).setAction(act)
            val pi = PendingIntent.getService(ctx, code, i,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            return Notification.Action.Builder(
                    Icon.createWithResource(ctx, android.R.drawable.ic_btn_speak_now),
                    label, pi).build()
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

        // 官网直读（OfficialSync 无障碍读胶囊+裁头像帧）：有它就以它为准，
        // 本地"听你说话"等词和父agent猜的状态绝不覆盖；仅长按通话中临时优先。
        @JvmField
        @Volatile
        var officialFrame: Bitmap? = null

        @JvmField
        @Volatile
        var officialDrawable: android.graphics.drawable.Drawable? = null

        // 同存在(2026-12-21 03:33用户定):左边工作形象与右边实时通话形象分槽,
        // 通话帧绝不覆盖左图。workFrame=官网胶囊工作形象,callFrame=通话大图帧。
        @JvmField
        @Volatile
        var workFrame: Bitmap? = null

        @JvmField
        @Volatile
        var callFrame: Bitmap? = null

        @JvmField
        @Volatile
        var callFrameAt: Long = 0

        /** 实时通话帧只进右槽,不动左工作形象/状态文字。 */
        @JvmStatic
        fun postCallFrame(frame: Bitmap) {
            callFrame = frame
            callFrameAt = System.currentTimeMillis()
            officialListener?.run()
        }

        @JvmStatic
        fun clearCallFrame() {
            if (callFrame != null) {
                callFrame = null
                officialListener?.run()
            }
        }

        @JvmField
        @Volatile
        var officialText: String = ""
        // 整份头像样本带时刻和可信度。旧三散字段让旧 sha 赖着不走：
        // 选中 img、fetch 没回来、fetch 失败，岛都抱着旧身份装确定
        @Volatile var pageAvatar: AvatarSample? = null
        @Volatile var callMicDead: Boolean = false   // 心跳判的麦没信号，界面明说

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

        /** 官网真实状态/真实帧上岛。text 原样，frame 为裁切的官网头像帧（可空=只更新文字）。 */
        @JvmStatic
        fun postOfficial(ctx: Context, text: String?, frame: Bitmap?) {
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
            if (frame != null) { officialFrame = frame; workFrame = frame } // 官网胶囊帧=左工作形象
            lastNotifyAt = System.currentTimeMillis()
            officialListener?.run() // 唯一显示：圆形自绘岛刷新；系统超级岛停发
        }

        /**
         * 状态连续读不到、或陈旧到要重载时把旧值真清掉。以前空状态静默
         * 跳过，旧值就一直挂在岛上；清完岛回常态「奶龙」，新值来了再上。
         */
        @JvmStatic
        fun clearOfficial(why: String) {
            if (officialText.isEmpty()) return
            RunLog.i("岛", "清掉旧的官网状态「" + officialText.take(26) + "」，岛回常态 | " + why)
            officialText = ""; officialState = ""; officialDialogue = ""
            officialAt = 0; curState = "奶龙"; curDialogue = "奶龙"
            officialListener?.run()
        }

        // 岛字幕(2026-12-21用户:汇报时岛往下来,说的话生成文字)。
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
            if (hasOfficial()) postOfficial(ctx, officialText, null)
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
            postStatus(ctx, state, dialogue, false, true) // 官网状态进收起药丸,不浮岛挡屏(21:43实测浮岛常驻展开)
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
            floatNext = floatIt
            curState = state; if (!dialogue.isNullOrEmpty()) curDialogue = dialogue
            android.util.Log.i("NailongIsland", "statusLen=" + curState.length + " dialogueLen=" + curDialogue.length)
            officialListener?.run()
        }

        @JvmField
        @Volatile
        var lastFreshAt: Long = 0

        @JvmField
        @Volatile
        var freshSeed: Int = 0

        /** 动画帧刷新：只换图；每10秒取消重发一次防岛超时隐藏(22:03真因)。 */
        @JvmStatic
        fun refreshFrame(ctx: Context) {
            lastNotifyAt = System.currentTimeMillis()
            officialListener?.run()
        }

        @JvmStatic
        fun build(ctx: Context, title: String, content: String, sub: String): Notification {
            ensureChannel(ctx)
            frameIdx++
            val picKeys = arrayOf("miui.focus.pic_liveupdate", "miui.focus.pic_ticker_pic", "nailong_icon", "miui.focus.pic_liveupdate")
            curPic = picKeys[Math.abs(freshSeed) % picKeys.size] // 轮换图键防SystemUI同内容去重隐藏岛
            val contentText = content + " ".substring(0, 0) + String(CharArray(Math.abs(freshSeed) % 4)).replace("\u0000", " ")
            val frame = officialFrame ?: nailongFrame(ctx) // 官网真实头像帧优先
            val icon = Icon.createWithBitmap(frame)

            val pics = Bundle()
            pics.putParcelable(curPic, icon)
            pics.putParcelable("nailong_icon", icon)
            pics.putParcelable("miui.focus.pic_ticker_pic", icon)
            pics.putParcelable("miui.focus.pic_liveupdate", icon)

            val extras = Bundle()
            extras.putString("miui.focus.param", buildParamJson(sub, contentText, title))
            extras.putBundle("miui.focus.pics", pics)
            extras.putBoolean("miui.focus.isFocus", true)
            try {
                val rv = RemoteViews(ctx.packageName, R.layout.island_expand)
                rv.setImageViewBitmap(R.id.island_body,
                        officialFrame ?: NailongRenderer.expandFrame(ctx, sub))
                rv.setTextViewText(R.id.island_state, sub)
                rv.setTextViewText(R.id.island_dialogue, contentText)
                extras.putParcelable("miui.focus.rv.island.expand", rv)
            } catch (e: Exception) { android.util.Log.e("NailongIsland", "rv expand failed", e) }
            extras.putParcelable("miui.focus.pic_ticker", icon)
            extras.putParcelable("miui.focus.action_1", pending(ctx, ShellService.ACTION_WAKE, 11))
            extras.putParcelable("miui.focus.action_2", pending(ctx, ShellService.ACTION_SCAN, 12))
            val actBundle = Bundle()
            actBundle.putParcelable("action_1", pending(ctx, ShellService.ACTION_WAKE, 11))
            actBundle.putParcelable("action_2", pending(ctx, ShellService.ACTION_SCAN, 12))
            extras.putBundle("miui.focus.actions", actBundle)

            // 点岛不跳APP页：直接岛内语音通话
            val open = Intent(ctx, ShellService::class.java).setAction(ShellService.ACTION_WAKE)
            val pi = PendingIntent.getService(ctx, 0, open,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

            val b = if (Build.VERSION.SDK_INT >= 26)
                Notification.Builder(ctx, CHANNEL_ID)
            else
                Notification.Builder(ctx)
            return b.setSmallIcon(android.R.drawable.ic_btn_speak_now)
                    .setLargeIcon(frame)
                    .setContentTitle(sub)
                    .setContentText(contentText)
                    .setSubText(sub)
                    .setOngoing(true)
                    .setOnlyAlertOnce(true)
                    .setVisibility(Notification.VISIBILITY_SECRET) // s137锁屏不露焦点通知
                    .setWhen(System.currentTimeMillis()).setNumber(freshSeed)
                    .setShowWhen(false)
                    .setContentIntent(pi)
                    .setExtras(extras)
                    .addAction(action(ctx, ShellService.ACTION_WAKE, "和奶龙通话", 2))
                    .addAction(action(ctx, ShellService.ACTION_SCAN, "分析窗口", 3))
                    .addAction(action(ctx, ShellService.ACTION_PAUSE, "暂停录音", 1))
                    .build()
        }
    }
}
