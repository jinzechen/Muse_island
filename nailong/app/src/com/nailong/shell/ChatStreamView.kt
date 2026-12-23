package com.nailong.shell

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Shader
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * 唯一对话流（第十四条：对话只有一个主人）。
 *
 * 通话字幕、打字、分析结果、系统说明全按时间进这一条，旧版的字幕卡加
 * 消息流两份、卡叠卡露半截旧字，到这里为止。官网一条消息一个 id，
 * [upsertCaption] 按 id 原地长大，同一句话在页面上只出现一处。
 *
 * 视口高度由外层布局给死（权重吃剩余空间），长回复在视口里面滚，
 * 永远顶不到电平、输入和通话栏——这是结构，不是运气。自动跟尾，
 * 用户上滑看旧的就不抢滚动，只在底部留一颗带黄点的向下箭头。顶部真渐隐
 * （DST_OUT，旧字淡出去，不是被盒子盖住切半行）。
 *
 * 字号：奶龙 20sp 行高 1.4，用户 17sp 灰气泡，旧内容同字号只降明度。
 * 没送达的话标发送中/失败加一键重发，不画假回显。
 */
class ChatStreamView(ctx: Context) : FrameLayout(ctx) {

    enum class Who { NAILONG, USER, NOTICE }

    /** s220:取回的正文可读才上摘录,二进制乱码不许糊卡面。 */
    private fun isReadableText(t: String): Boolean {
        // s232:Promise序列化出的{}不是正文,不许上卡面/预览
        if (t.trim() in setOf("{}", "[]", "null", "undefined")) return false
        val head = t.take(4096); if (head.isEmpty()) return false
        val bad = head.count { it.code < 9 || it.code in 14..31 || it.code == 0xFFFD }
        return bad < head.length * 0.02
    }

    class Entry internal constructor(
        val key: String, val who: Who, val root: LinearLayout,
        val text: TextView, val meta: TextView, val actions: LinearLayout,
        val imgWrap: FrameLayout, val img: android.widget.ImageView,
        val imgStatus: TextView, val files: LinearLayout,
        val playBadge: TextView, val durBadge: TextView
    ) { var body: String = "" }

    private val scroll = FadingScrollView(ctx)
    private val list = LinearLayout(ctx)
    private val newPill: Button
    private val entries = ArrayList<Entry>()
    private var seq = 0L
    private var following = true

    init {
        list.orientation = LinearLayout.VERTICAL
        list.setPadding(dp(2), dp(10), dp(2), dp(8))
        // 内容不满一屏时贴底长，最新一句永远在电平上方、眼睛不用找
        list.gravity = Gravity.BOTTOM
        scroll.isVerticalScrollBarEnabled = false
        scroll.isFillViewport = true
        scroll.addView(list, FrameLayout.LayoutParams(
            LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(scroll, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        scroll.setOnScrollChangeListener { _, _, y, _, _ ->
            following = distanceToBottom(y) <= dp(56)
            if (following) hideNewPill()
        }
        newPill = iconOnlyButton(ctx, "new-talk", "有新话，点这里滚到底",
            NailongColors.GLASS_FILL_SOLID, NailongColors.TEXT, iconDp = 20,
            stroke = NailongColors.BORDER).apply {
            visibility = GONE; elevation = dp(6).toFloat()
            setOnClickListener { scrollToBottom(smooth = true) }
        }
        addView(newPill, LayoutParams(dp(48), dp(48)).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL; bottomMargin = dp(6)
        })
    }

    // ---------- 进流的四个口，此外没有第五个 ----------

    /**
     * 官网真文字（字幕和打字回复都是它）：同一 id 原地更新，新 id 才新起
     * 一条。协调者只喂 FocusNotif 的 lastCaptionId/Text，本地绝不另抄一份。
     */
    fun upsertCaption(id: String, text: String) {
        val body = text.trim()
        if (body.isEmpty()) return
        val key = "cap:" + id.ifEmpty { body.hashCode().toString() }
        val existing = entries.lastOrNull { it.key == key }
        if (existing != null) {
            if (existing.body == body) return
            existing.body = body; existing.text.text = body
            existing.text.visibility = VISIBLE
            afterChange(existing)
            return
        }
        // 同一句话换了 id 又来一遍（官网重挂消息时见过）：不重复上屏
        if (entries.lastOrNull { it.who == Who.NAILONG }?.body == body) return
        val e = newEntry(key, Who.NAILONG, body)
        afterChange(e)
    }

    /** s144 网页端文件条目：名字/地址/大小，点按下载到 Download。 */
    class WebFile(rawName: String, val url: String, val size: String,
                  val thumb: String = "", val kind: String = "",
                  val text: String = "", val msgId: String = "", val role: String = "") {
        // s238:用户自己上传的文件不要下载钮;判不出角色保留下载钮
        val mine: Boolean get() = role == "user"
        // s220:哈希/UUID名不许上卡,兜底真名带扩展名,下载落盘也不用哈希名
        val name: String = if (isHashy(rawName))
            if (kind.isNotEmpty()) "文件." + kind else "文件" else rawName
        val nameWasHash: Boolean = isHashy(rawName)
        // s220:ext依次认卡名扩展名、JS上报kind、URL扩展名
        val ext: String get() {
            val byName = name.substringAfterLast('.', "").lowercase()
            if (byName in KNOWN_EXT) return if (byName == "markdown") "md" else byName
            if (kind.isNotEmpty()) return kind
            val byUrl = url.substringBefore('?').substringAfterLast('.', "").lowercase()
            return if (byUrl in KNOWN_EXT) byUrl else byName
        }
        val isImage get() = ext in setOf("png","jpg","jpeg","gif","webp","bmp")
        val isVideo get() = ext in setOf("mp4","mov","webm","mkv")
        val isAudio get() = ext in setOf("mp3","wav","m4a","aac","ogg","flac")
        val isText get() = isMd || ext in setOf("txt","json","csv","log","xml","html","kt","java","py","js","ts","sh","yml","yaml","toml","ini")
        // s220:未知/无扩展名也先取正文摘录,身份丢了不等于内容看不见
        val mayBeText get() = isText || ext.isEmpty() ||
            ext !in setOf("png","jpg","jpeg","gif","webp","bmp","mp4","mov","webm","mkv",
                "mp3","wav","m4a","aac","ogg","flac","pdf","zip","docx","xlsx","pptx","apk","jar")
        val stem: String get() = name.lowercase().substringBeforeLast('.')
            .replace(Regex("^(markdown|md|pdf|docx?|xlsx?|pptx?|zip)[._-]"), "")
        // s192:网页卡名常无扩展名(只标MD类型),认名字/地址/大小行里的类型
        val isMd: Boolean get() {
            val n = name.lowercase(); val u = url.lowercase().substringBefore('?')
            return kind == "md" || n.endsWith(".md") || n.endsWith(".markdown") ||
                u.endsWith(".md") || u.endsWith(".markdown") ||
                Regex("(^|[^a-z])md([^a-z]|$)").containsMatchIn(size.lowercase())
        }
        companion object {
            val KNOWN_EXT = setOf("md","markdown","pdf","doc","docx","xls","xlsx","ppt","pptx",
                "txt","csv","json","zip","mp4","mov","webm","mkv","mp3","wav","m4a","aac",
                "ogg","flac","png","jpg","jpeg","gif","webp","bmp","apk","jar","log","xml",
                "html","kt","java","py","js","ts","sh","yml","yaml","toml","ini")
            fun isHashy(n: String): Boolean {
                val s = n.substringBeforeLast('.').replace("-", "").replace("_", "")
                return s.length >= 16 && s.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
            }
        }
    }

    /**
     * s144 文件卡：网页消息里的文件在对话框里显示，整卡可点下载。
     * 清单签名没变不重渲染（去抖，不闪）；纯文件消息建条目藏空文本。
     * HIG：文件名中间省略保扩展名、副行带大小、命中区≥48dp、成败就近明说。
     */
    private val seenFileStems = HashMap<String, String>()
    fun setCaptionFiles(id: String, json: String, onDownload: (WebFile) -> Unit,
        onPreview: (WebFile) -> Unit = onDownload,
        onShare: (WebFile) -> Unit = onDownload,
        onThumb: ((WebFile, (android.graphics.Bitmap?) -> Unit) -> Unit)? = null,
        onSnippet: ((WebFile, (String?) -> Unit) -> Unit)? = null) {
        // s232:清单带正文时json可达256KB,没变就别反复解析
        entries.lastOrNull { it.key == "cap:" + id }?.let {
            if (it.files.tag == json) return }
        val files = ArrayList<WebFile>()
        try {
            val arr = org.json.JSONArray(json)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val url = o.optString("url"); if (url.isEmpty()) continue
                files.add(WebFile(o.optString("name").ifEmpty { "download" },
                    url, o.optString("size"), o.optString("thumb"),
                    o.optString("kind").lowercase(),
                    o.optString("text"), o.optString("msg"), o.optString("role")))
            }
        } catch (ignored: Exception) {}
        if (files.isEmpty()) return
        // s211 同一文件只留一张卡:跨条目/同条目按干名去重,重复上报不叠卡
        val deduped = ArrayList<WebFile>()
        for (f in files) {
            val owner = seenFileStems[f.stem]
            // s225:去重只防同屏重复;owner条目已被清掉,同名文件重新上卡
            if (owner != null && owner != id &&
                entries.any { it.key == "cap:" + owner }) continue
            if (deduped.any { it.stem == f.stem }) continue
            seenFileStems[f.stem] = id; deduped.add(f)
        }
        if (deduped.isEmpty()) return
        files.clear(); files.addAll(deduped)
        val key = "cap:" + id
        var e = entries.lastOrNull { it.key == key }
        if (e == null) {
            e = newEntry(key, Who.NAILONG, "")
            e.text.visibility = GONE
        }
        if (e.files.tag == json) return
        e.files.tag = json
        e.files.removeAllViews()
        e.files.visibility = VISIBLE
        for (f in files) {
            val ext = f.ext.uppercase()
            val card = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = roundedBg(NailongColors.GLASS_FILL, dp(16).toFloat(),
                    NailongColors.BORDER_SOFT, dp(1))
                setPadding(dp(8), dp(6), dp(14), dp(6))
                minimumHeight = dp(56)
                isClickable = true
                contentDescription = "文件 " + f.name + "，点按预览" + (if (f.mine) "" else "，下载钮下载") + "，共享钮其他软件打开"
                setOnClickListener { onPreview(f) }
            }
            // s204/s205:下载钮+共享钮贴在文件右边,点卡预览
            val btn = iconOnlyButton(context, "download",
                "下载 " + f.name + " 到 Download 文件夹",
                NailongColors.GRAY_BTN_DIM, NailongColors.TEXT, iconDp = 22)
            btn.setOnClickListener { onDownload(f) }
            val shareBtn = iconOnlyButton(context, "share",
                "共享 " + f.name + " 到其他软件打开",
                NailongColors.GRAY_BTN_DIM, NailongColors.TEXT, iconDp = 22)
            shareBtn.setOnClickListener { onShare(f) }
            val col = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            val nameView = TextView(context).apply {
                text = f.name; textSize = 16f; setTextColor(NailongColors.TEXT)
                maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
            }
            col.addView(nameView)
            val subView = TextView(context).apply {
                text = listOf(ext, f.size, if (f.mine) "点按预览" else "点按预览 · 下载钮下载")
                    .filter { it.isNotEmpty() }.joinToString(" · ")
                textSize = 13f; setTextColor(NailongColors.TEXT_SEC); maxLines = 1
            }
            col.addView(subView)
            // s209 卡面见内容:左56dp缩略图(真图/海报),无图类型字占位
            val thumbBox = FrameLayout(context).apply {
                background = roundedBg(NailongColors.GRAY_BTN_DIM, dp(12).toFloat())
                clipToOutline = true
            }
            val thumbImg = android.widget.ImageView(context).apply {
                scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
                contentDescription = f.name + " 缩略图"
            }
            val thumbLabel = TextView(context).apply {
                text = if (f.isVideo) "▶" else ext.ifEmpty { "FILE" }
                textSize = if (f.isVideo) 20f else 12f; gravity = Gravity.CENTER
                setTextColor(NailongColors.TEXT)
            }
            thumbBox.addView(thumbLabel, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            thumbBox.addView(thumbImg, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            card.addView(thumbBox, LinearLayout.LayoutParams(dp(56), dp(56)))
            if ((f.isImage || f.isVideo) && onThumb != null) {
                onThumb.invoke(f) { bmp ->
                    if (bmp != null) post {
                        thumbImg.setImageBitmap(bmp)
                        if (!f.isVideo) thumbLabel.visibility = GONE
                    }
                }
            }
            // s209 文本类卡内正文摘录3行;s220未知类型也取,身份丢了内容还在
            if (f.mayBeText && (f.text.isNotBlank() || onSnippet != null)) {
                val snip = TextView(context).apply {
                    textSize = 12.5f; setTextColor(NailongColors.TEXT_SEC)
                    maxLines = 3; ellipsize = android.text.TextUtils.TruncateAt.END
                    typeface = Typeface.MONOSPACE; visibility = GONE
                }
                col.addView(snip)
                val deliver: (String?) -> Unit = { t ->
                    if (!t.isNullOrBlank() && isReadableText(t)) post {
                        snip.text = t.replace(Regex("\\s+"), " ").trim().take(240)
                        snip.visibility = VISIBLE
                        // s220:正文首行是Markdown标题就回填真名+MD类型字
                        val head = t.lineSequence().map { it.trim() }
                            .firstOrNull { it.isNotEmpty() } ?: ""
                        if (head.startsWith("#")) {
                            val title = head.trimStart('#').trim().take(60)
                            if (title.isNotEmpty() && (f.nameWasHash || f.name == "文件" ||
                                    f.name.startsWith("文件."))) {
                                nameView.text = title + ".md"
                                thumbLabel.text = "MD"
                                subView.text = listOf("MD", f.size, if (f.mine) "点按预览" else "点按预览 · 下载钮下载")
                                    .filter { it.isNotEmpty() }.joinToString(" · ")
                            }
                        }
                    }
                }
                if (f.text.isNotBlank()) deliver(f.text) else onSnippet?.invoke(f, deliver)
            }
            card.addView(col, LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(10) })
            if (!f.mine) card.addView(btn, LinearLayout.LayoutParams(dp(48), dp(48)))
            card.addView(shareBtn, LinearLayout.LayoutParams(dp(48), dp(48)))
            e.files.addView(card, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
        }
        afterChange(e)
    }

    /** 用户打的/点的。返回条目键，送达与否回来标在同一条上。 */
    fun addUser(text: String): String {
        val key = "user:" + (++seq)
        val e = newEntry(key, Who.USER, text.trim())
        following = true            // 自己刚说的话，镜头就该跟过去
        afterChange(e)
        return key
    }

    /** 本地说明（没拿到截图、通话结束了这类），不是奶龙在官网说的话。 */
    fun addNotice(text: String) {
        val t = text.trim(); if (t.isEmpty()) return
        if (entries.lastOrNull()?.let { it.who == Who.NOTICE && it.body == t } == true) return
        afterChange(newEntry("notice:" + (++seq), Who.NOTICE, t))
    }

    fun markSending(key: String) = setMeta(key, "发送中…", null)
    fun markSent(key: String) = setMeta(key, "", null)

    /** 失败看得见、输入不丢、能一键重发。红只给挂断，这里靠字和形态说清。 */
    fun markFailed(key: String, reason: String, onRetry: (() -> Unit)?) {
        setMeta(key, "没发出去" + if (reason.isNotEmpty()) " · $reason" else "", onRetry)
    }

    /** 送达队列的用户条目：用队列 id 当键，重启后同一条还是同一条（十四问集成补的口子）。 */
    fun addUser(key: String, text: String): String {
        entries.lastOrNull { it.key == key }?.let { return key }
        val e = newEntry(key, Who.USER, text.trim())
        afterChange(e)
        return key
    }

    /**
     * 队列状态行：[human] 原样上屏，一个字不拼。未知是「没确认到，可能
     * 已经发了」，排队是排队，都不许被 markFailed 拼成「没发出去」。
     */
    /**
     * 截到的/选到的图进对话流（第 3 段）。用户点了眼睛只看到一句话、
     * 看不到刚截的那张图，这就是补法：落盘的那份文件直接当缩略图，
     * 送达状态挂在图角上。同一文件只解码一次，队列每变一次就重解
     * 一张图是自己找卡。
     */
    fun setQueueImage(key: String, file: java.io.File?) {
        val e = entries.lastOrNull { it.key == key } ?: return
        if (file == null || !file.exists()) { e.imgWrap.visibility = GONE; return }
        val sig = file.absolutePath + "/" + file.length()
        if (e.img.tag == sig) { e.imgWrap.visibility = VISIBLE; return }
        val bmp = try {
            val o = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeFile(file.absolutePath, o)
            var sample = 1
            while (o.outWidth / sample > 720 || o.outHeight / sample > 960) sample *= 2
            android.graphics.BitmapFactory.decodeFile(file.absolutePath,
                android.graphics.BitmapFactory.Options().apply { inSampleSize = sample })
        } catch (x: Exception) { null }
        if (bmp == null) { e.imgWrap.visibility = GONE; return }
        e.img.tag = sig
        e.img.setImageBitmap(bmp)
        // 宽封顶 232dp、高封顶 300dp，等比。整屏截图缩进来也认得出是哪屏
        val maxW = dp(232); val maxH = dp(300)
        var w = maxW; var h = (bmp.height.toFloat() * w / bmp.width).toInt()
        if (h > maxH) { h = maxH; w = (bmp.width.toFloat() * h / bmp.height).toInt() }
        e.imgWrap.layoutParams = LinearLayout.LayoutParams(w, h).apply { topMargin = dp(6) }
        e.imgWrap.visibility = VISIBLE
        if (following) scrollToBottom()
    }

    /** s168视频卡:海报+播放徽+时长,点卡内嵌播放/暂停。无海报也占位显示。 */
    fun setQueueVideo(key: String, thumb: java.io.File?, video: java.io.File?,
                      durationMs: Long, sizeBytes: Long) {
        val e = entries.lastOrNull { it.key == key } ?: return
        if (thumb != null && thumb.exists()) setQueueImage(key, thumb)
        else {
            e.imgWrap.layoutParams = LinearLayout.LayoutParams(dp(232), dp(150)).apply {
                topMargin = dp(6)
            }
            e.imgWrap.visibility = VISIBLE
        }
        e.playBadge.visibility = VISIBLE
        val sec = durationMs / 1000
        e.durBadge.text = if (durationMs > 0)
            String.format("%d:%02d", sec / 60, sec % 60) else ""
        e.durBadge.visibility = if (durationMs > 0) VISIBLE else GONE
        e.imgWrap.contentDescription = "视频" +
            (if (durationMs > 0) " " + e.durBadge.text else "") + "，点按播放"
        if (video != null && video.exists()) {
            e.imgWrap.isClickable = true
            e.imgWrap.setOnClickListener {
                try {
                    val vv = android.widget.VideoView(context)
                    vv.setVideoPath(video.absolutePath)
                    e.imgWrap.addView(vv, LayoutParams(
                        LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
                    e.playBadge.visibility = GONE
                    vv.setOnCompletionListener {
                        e.imgWrap.removeView(vv); e.playBadge.visibility = VISIBLE
                    }
                    vv.start()
                    RunLog.i("按钮", "你点开对话框视频卡播放")
                } catch (x: Exception) {
                    RunLog.w("按钮", "视频卡播放失败:" + x.javaClass.simpleName)
                }
            }
        }
        if (following) scrollToBottom()
    }

    /** s168全文件卡:非图非视频也显示扩展名/名字/大小,不只剩一行文件名。 */
    fun setQueueFileCard(key: String, name: String, mime: String, sizeBytes: Long) {
        val e = entries.lastOrNull { it.key == key } ?: return
        val sig = name + "/" + sizeBytes
        if (e.files.tag == sig) { e.files.visibility = VISIBLE; return }
        e.files.tag = sig; e.files.removeAllViews(); e.files.visibility = VISIBLE
        val ext = name.substringAfterLast('.', mime.substringAfterLast('/'))
            .uppercase().take(8).ifEmpty { "FILE" }
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            background = roundedBg(NailongColors.GLASS_FILL, dp(16).toFloat(),
                NailongColors.BORDER_SOFT, dp(1))
            setPadding(dp(12), dp(10), dp(14), dp(10)); minimumHeight = dp(56)
            contentDescription = "文件 " + name
        }
        card.addView(TextView(context).apply {
            text = ext; textSize = 13f; gravity = Gravity.CENTER
            setTextColor(NailongColors.TEXT)
            background = roundedBg(NailongColors.GRAY_BTN_DIM, dp(10).toFloat())
            setPadding(dp(8), dp(10), dp(8), dp(10))
        }, LinearLayout.LayoutParams(dp(56), dp(48)))
        val col = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        col.addView(TextView(context).apply {
            text = name; textSize = 16f; setTextColor(NailongColors.TEXT)
            maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
        })
        col.addView(TextView(context).apply {
            text = ext + " · " + FilePolicy.humanBytes(sizeBytes) +
                (if (mime.isNotEmpty()) " · " + mime else "")
            textSize = 13f; setTextColor(NailongColors.TEXT_SEC); maxLines = 1
        })
        card.addView(col, LinearLayout.LayoutParams(0,
            LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(10) })
        e.files.addView(card, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })
        if (following) scrollToBottom()
    }

    fun markQueue(key: String, human: String, onTap: (() -> Unit)? = null) {
        val e = entries.lastOrNull { it.key == key } ?: return
        // v50 打字闪烁:状态没变不 setText、不滚动。旧写法每轮全量
        // setText+scrollToBottom,打字触发巡检就整流闪。
        if (e.imgWrap.visibility == VISIBLE) {
            val vis = if (human.isEmpty()) GONE else VISIBLE
            if (e.imgStatus.text.toString() == human && e.imgStatus.visibility == vis &&
                e.meta.visibility == GONE) return
            e.imgStatus.text = human
            e.imgStatus.visibility = vis
            e.meta.visibility = GONE
            if (following) scrollToBottom()
            return
        }
        val vis = if (human.isEmpty()) GONE else VISIBLE
        if (e.meta.text.toString() == human && e.meta.visibility == vis &&
            e.meta.isClickable == (onTap != null)) return
        e.meta.text = human
        e.meta.visibility = vis
        e.meta.setOnClickListener(if (onTap == null) null else OnClickListener { onTap() })
        e.meta.isClickable = onTap != null
        if (following) scrollToBottom()
    }

    /** 队列条目下面的小钮排（重发先对账/打开网页/跳过/删掉）。空表就收起来。 */
    fun setQueueActions(key: String, acts: List<Pair<String, () -> Unit>>) {
        val e = entries.lastOrNull { it.key == key } ?: return
        val sig = acts.joinToString("|") { it.first }
        if (e.actions.tag == sig) return
        e.actions.tag = sig
        e.actions.removeAllViews()
        e.actions.visibility = if (acts.isEmpty()) GONE else VISIBLE
        for ((label, act) in acts) {
            // 控件零文字：标签进 contentDescription，钮上只有图标。
            // 队列那几件事各有各的形，认不出的兜底用时间线也不写字
            val icon = when {
                label.contains("重发") -> "retry"
                label.contains("跳过") -> "skip"
                label.contains("清理") -> "clean"
                label.contains("网页") -> "globe"
                label.contains("删") -> "trash"
                label.contains("发给奶龙") -> "send"
                label.contains("分析") -> "eye-screen"
                label.contains("复制") -> "copy"
                else -> "log"
            }
            val btn = iconOnlyButton(context, icon, label,
                NailongColors.GRAY_BTN_DIM, NailongColors.TEXT, iconDp = 20)
            btn.setOnClickListener { act() }
            e.actions.addView(btn, LinearLayout.LayoutParams(dp(46), dp(46)).apply {
                topMargin = dp(6); leftMargin = dp(8)
            })
        }
    }

    fun removeEntry(key: String) {
        val e = entries.lastOrNull { it.key == key } ?: return
        entries.remove(e); list.removeView(e.root)
    }

    fun hasEntry(key: String): Boolean = entries.any { it.key == key }

    /** 本地说明加一颗动作钮（提取文字的「发给奶龙」走这里）。 */
    fun addNoticeWithAction(text: String, label: String, act: () -> Unit) {
        val t = text.trim(); if (t.isEmpty()) return
        val key = "notice:" + (++seq)
        afterChange(newEntry(key, Who.NOTICE, t))
        setQueueActions(key, listOf(label to act))
    }

    /**
     * 提取到的当前屏幕文字（收官段）：一张玻璃气泡，头一行说清哪一屏、
     * 多少条，正文是整理好的人读顺序。长按整张复制正文，下面还有复制
     * 和发给奶龙两颗图标钮——复制这种事不该靠猜手势。
     */
    fun addScreenText(header: String, body: String, onSend: (() -> Unit)?) {
        val key = "notice:" + (++seq)
        val e = newEntry(key, Who.NOTICE, header + "\n" + body)
        e.text.textSize = AppleTokens.BODY // s119气泡Body17
        e.text.setTextColor(NailongColors.TEXT)
        e.text.background = roundedBg(NailongColors.GLASS_FILL, dp(18).toFloat(),
            NailongColors.BORDER_SOFT, dp(1))
        e.text.setPadding(dp(16), dp(12), dp(16), dp(12))
        e.text.setTextIsSelectable(false)
        fun copy() {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE)
                as android.content.ClipboardManager
            cm.setPrimaryClip(android.content.ClipData.newPlainText("屏幕文字", body))
            RunLog.i("按钮", "你复制了提取的屏幕文字 | " + body.length + "字")
            try {
                android.widget.Toast.makeText(context, "屏幕文字复制好了",
                    android.widget.Toast.LENGTH_SHORT).show()
            } catch (ignored: Exception) {}
        }
        e.text.setOnLongClickListener { copy(); true }
        e.text.contentDescription = "提取到的屏幕文字，长按复制"
        following = true
        afterChange(e)
        val acts = ArrayList<Pair<String, () -> Unit>>()
        acts.add("复制屏幕文字" to { copy() })
        if (onSend != null) acts.add("发给奶龙" to onSend)
        setQueueActions(key, acts)
    }

    fun clearAll() {
        entries.clear(); list.removeAllViews(); following = true; hideNewPill()
        seenFileStems.clear() // s225:清屏连去重表一起清,不记仇
    }

    /**
     * 唤醒只清上一通的字幕和说明，队列气泡留着（第 3 段）。旧写法整流
     * 清掉再按 queueShowFrom 把已送达的挡在门外，s1 下次唤醒就没了——
     * 用户口径是两边当场看得见同一条，气泡跨唤醒保留是长按页这半。
     * 队列条目的键是发送号（s12 这样），字幕按消息 id 去重在 upsertCaption。
     */
    fun clearExceptQueue() {
        val gone = entries.filter { !it.key.matches(Regex("s\\d+")) }
        gone.forEach { list.removeView(it.root) }
        entries.removeAll(gone.toSet())
        seenFileStems.clear() // s225:唤醒清屏后文件卡要能重新上
        following = true; hideNewPill()
    }

    fun isEmpty(): Boolean = entries.isEmpty()

    // ---------- 内部 ----------

    private fun setMeta(key: String, meta: String, onRetry: (() -> Unit)?) {
        val e = entries.lastOrNull { it.key == key } ?: return
        e.meta.text = if (onRetry != null && meta.isNotEmpty()) "$meta　点这里重发" else meta
        e.meta.visibility = if (meta.isEmpty()) GONE else VISIBLE
        e.meta.setOnClickListener(if (onRetry == null) null else OnClickListener { onRetry() })
        e.meta.isClickable = onRetry != null
        if (following) scrollToBottom()
    }

    private fun newEntry(key: String, who: Who, body: String): Entry {
        val ctx = context
        val root = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val tv = TextView(ctx)
        val meta = TextView(ctx).apply {
            textSize = AppleTokens.FOOTNOTE; // s119 Footnote13 setTextColor(NailongColors.TEXT_SEC); visibility = GONE
            setPadding(dp(4), dp(3), dp(4), 0); minHeight = dp(28)
        }
        when (who) {
            Who.NAILONG -> {
                tv.textSize = 20f; tv.setTextColor(NailongColors.TEXT)
                tv.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                tv.setLineSpacing(0f, 1.4f)
                tv.setPadding(dp(2), 0, dp(14), 0)
                root.gravity = Gravity.START
            }
            Who.USER -> {
                tv.textSize = 17f; tv.setTextColor(NailongColors.TEXT)
                tv.setLineSpacing(0f, 1.32f)
                tv.background = roundedBg(NailongColors.USER_BUBBLE, dp(19).toFloat())
                tv.setPadding(dp(16), dp(10), dp(16), dp(10))
                tv.maxWidth = (resources.displayMetrics.widthPixels * 0.78f).toInt()
                meta.gravity = Gravity.END
                root.gravity = Gravity.END
            }
            Who.NOTICE -> {
                tv.textSize = 14f; tv.setTextColor(NailongColors.TEXT_SEC)
                tv.setLineSpacing(0f, 1.35f)
                tv.setPadding(dp(2), 0, dp(14), 0)
                root.gravity = Gravity.START
            }
        }
        tv.text = body
        root.addView(tv, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        // 缩略图位：圆角裁切，状态胶囊压在图角上（第 3 段）
        val img = android.widget.ImageView(ctx).apply {
            scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
        }
        val imgStatus = TextView(ctx).apply {
            textSize = 12f; setTextColor(NailongColors.TEXT)
            background = roundedBg(0xCC1C1C1E.toInt(), dp(12).toFloat())
            setPadding(dp(10), dp(4), dp(10), dp(4))
            maxWidth = dp(216)
        }
        val imgWrap = FrameLayout(ctx).apply {
            visibility = GONE
            background = roundedBg(NailongColors.GLASS_FILL_SOLID, dp(16).toFloat(),
                NailongColors.BORDER_SOFT, dp(1))
            clipToOutline = true
            addView(img, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            addView(imgStatus, LayoutParams(
                LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.BOTTOM or Gravity.START
                leftMargin = dp(8); bottomMargin = dp(8)
            })
        }
        // s168视频卡播放徽+时长胶囊(HIG:命中区大、状态就近)
        val playBadge = TextView(ctx).apply {
            text = "▶"; textSize = 26f; gravity = Gravity.CENTER
            setTextColor(NailongColors.TEXT)
            background = roundedBg(0xAA1C1C1E.toInt(), dp(28).toFloat())
            visibility = GONE
        }
        imgWrap.addView(playBadge, LayoutParams(dp(56), dp(56)).apply {
            gravity = Gravity.CENTER
        })
        val durBadge = TextView(ctx).apply {
            textSize = 12f; setTextColor(NailongColors.TEXT)
            background = roundedBg(0xCC1C1C1E.toInt(), dp(10).toFloat())
            setPadding(dp(8), dp(3), dp(8), dp(3)); visibility = GONE
        }
        imgWrap.addView(durBadge, LayoutParams(
            LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.BOTTOM or Gravity.END
            rightMargin = dp(8); bottomMargin = dp(8)
        })
        root.addView(imgWrap)
        val filesBox = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL; visibility = GONE
        }
        root.addView(filesBox, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        root.addView(meta)
        val actRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL; visibility = GONE
            gravity = if (who == Who.USER) Gravity.END else Gravity.START
        }
        root.addView(actRow)
        val lp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        lp.topMargin = if (entries.isEmpty()) 0 else dp(if (who == Who.NOTICE) 8 else 14)
        list.addView(root, lp)
        val e = Entry(key, who, root, tv, meta, actRow, imgWrap, img, imgStatus, filesBox, playBadge, durBadge).apply { this.body = body }
        entries.add(e)
        while (entries.size > 60) { list.removeView(entries[0].root); entries.removeAt(0) }
        return e
    }

    private fun afterChange(changed: Entry) {
        // 旧内容同字号只降明度：最新一条全亮，往上退成可回看的背景
        entries.forEachIndexed { i, e ->
            e.root.alpha = when (entries.size - 1 - i) { 0 -> 1f; 1 -> 0.88f; else -> 0.72f }
        }
        if (following) scrollToBottom()
        else if (changed === entries.lastOrNull()) newPill.visibility = VISIBLE
    }

    private fun distanceToBottom(y: Int = scroll.scrollY): Int {
        val content = list.height
        return (content - scroll.height - y).coerceAtLeast(0)
    }

    fun scrollToBottom(smooth: Boolean = false) {
        hideNewPill()
        scroll.post {
            val target = (list.height - scroll.height).coerceAtLeast(0)
            if (smooth) scroll.smoothScrollTo(0, target) else scroll.scrollTo(0, target)
            following = true
        }
    }

    private fun hideNewPill() { if (newPill.visibility != GONE) newPill.visibility = GONE }

    /** 顶部渐隐：画完内容再用 DST_OUT 把顶上 46dp 擦淡，滚到顶就不擦。 */
    private inner class FadingScrollView(ctx: Context) : ScrollView(ctx) {
        private val fadePaint = Paint().apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_OUT)
        }
        private var fadeShader: LinearGradient? = null
        private var fadeForHeight = 0

        init { overScrollMode = OVER_SCROLL_NEVER }

        override fun dispatchDraw(c: Canvas) {
            val fadePx = dp(46)
            if (scrollY <= 0 || height <= fadePx) { super.dispatchDraw(c); return }
            val strength = (scrollY.toFloat() / dp(24)).coerceIn(0f, 1f)
            val layer = c.saveLayer(0f, scrollY.toFloat(), width.toFloat(),
                (scrollY + height).toFloat(), null)
            super.dispatchDraw(c)
            if (fadeForHeight != fadePx) {
                fadeForHeight = fadePx
                fadeShader = LinearGradient(0f, 0f, 0f, fadePx.toFloat(),
                    0xFF000000.toInt(), 0x00000000, Shader.TileMode.CLAMP)
            }
            c.save(); c.translate(0f, scrollY.toFloat())
            fadePaint.shader = fadeShader
            fadePaint.alpha = (255 * strength).toInt()
            c.drawRect(0f, 0f, width.toFloat(), fadePx.toFloat(), fadePaint)
            c.restore()
            c.restoreToCount(layer)
        }
    }
}
