package io.github.jinzechen.museisland

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.ImageView
import android.widget.VideoView

/** s181 MD 渲染预览：标题/粗斜/代码/列表/引用/链接/表格行，纯原生排版。 */
object MdRender {
    fun render(md: String): CharSequence {
        val out = SpannableStringBuilder()
        var inCode = false
        for (raw in md.replace("\r\n", "\n").split("\n")) {
            val line = raw
            if (line.trimStart().startsWith("```")) { inCode = !inCode; continue }
            val start = out.length
            when {
                inCode -> {
                    out.append(line).append("\n")
                    out.setSpan(TypefaceSpan("monospace"), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    out.setSpan(BackgroundColorSpan(0x33FFFFFF), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                line.startsWith("#") -> {
                    val level = line.takeWhile { it == '#' }.length.coerceIn(1, 6)
                    val text = line.drop(level).trim()
                    out.append(text).append("\n\n")
                    out.setSpan(StyleSpan(Typeface.BOLD), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    out.setSpan(RelativeSizeSpan(when (level) { 1 -> 1.6f; 2 -> 1.4f; 3 -> 1.2f; else -> 1.05f }),
                        start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                line.trim() == "---" || line.trim() == "***" -> out.append("─".repeat(24)).append("\n")
                line.trimStart().startsWith(">") -> {
                    appendInline(out, "│ " + line.trimStart().drop(1).trim()); out.append("\n")
                }
                Regex("^\\s*[-*+]\\s+.*").matches(line) -> {
                    appendInline(out, "•  " + line.trimStart().drop(2).trim()); out.append("\n")
                }
                Regex("^\\s*\\d+[.)]\\s+.*").matches(line) -> {
                    appendInline(out, line.trim()); out.append("\n")
                }
                line.trimStart().startsWith("|") -> {
                    val cells = line.trim().trim('|').split("|").map { it.trim() }
                    if (cells.all { it.matches(Regex(":?-{2,}:?")) }) continue
                    appendInline(out, cells.joinToString("   ")); out.append("\n")
                }
                line.isBlank() -> out.append("\n")
                else -> { appendInline(out, line.trim()); out.append("\n") }
            }
        }
        return out
    }

    private fun appendInline(out: SpannableStringBuilder, s: String) {
        var rest = s
        val re = Regex("(\\*\\*[^*]+\\*\\*|`[^`]+`|\\[[^]]+]\\([^)]+\\)|\\*[^*]+\\*)")
        while (true) {
            val m = re.find(rest) ?: break
            out.append(rest.substring(0, m.range.first))
            val tok = m.value; val start = out.length
            when {
                tok.startsWith("**") -> {
                    out.append(tok.drop(2).dropLast(2))
                    out.setSpan(StyleSpan(Typeface.BOLD), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                tok.startsWith("`") -> {
                    out.append(tok.drop(1).dropLast(1))
                    out.setSpan(TypefaceSpan("monospace"), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    out.setSpan(BackgroundColorSpan(0x33FFFFFF), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                tok.startsWith("[") -> out.append(tok.substringAfter("[").substringBefore("]"))
                else -> {
                    out.append(tok.drop(1).dropLast(1))
                    out.setSpan(StyleSpan(Typeface.ITALIC), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }
            rest = rest.substring(m.range.last + 1)
        }
        out.append(rest)
    }
}

/** s209 全类型预览层(Quick Look式):文本/md渲染、图片大图、音视频内嵌播、
 * PDF首图+页数、压缩包目录、其余元信息;下载/共享/关闭命中≥44。 */
class MdPreviewView(ctx: Context) : FrameLayout(ctx) {
    private val title = TextView(ctx)
    private val body = TextView(ctx)
    private val image = ImageView(ctx)
    private val video = VideoView(ctx)
    var onDownload: () -> Unit = {}
    var showDownload: Boolean = true
        set(v) { field = v; dlBtn.visibility = if (v) VISIBLE else GONE }
    var onShare: () -> Unit = {}
    var onClose: () -> Unit = {}
    private lateinit var dlBtn: android.view.View

    init {
        elevation = dp(30).toFloat()
        isClickable = true
        addView(FrostedView(ctx, 28f), LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        val col = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(14), dp(18), dp(14))
        }
        val head = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        }
        title.apply {
            textSize = 17f; setTextColor(IslandColors.TEXT); maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        head.addView(title, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        dlBtn = iconOnlyButton(ctx, "download", "下载到 Download 文件夹",
            IslandColors.YELLOW, Color.BLACK, iconDp = 22, stroke = 0)
        dlBtn.setOnClickListener { onDownload() }
        head.addView(dlBtn, LinearLayout.LayoutParams(dp(44), dp(44)))
        val sh = iconOnlyButton(ctx, "share", "共享到其他软件打开", iconDp = 20)
        sh.setOnClickListener { onShare() }
        head.addView(sh, LinearLayout.LayoutParams(dp(44), dp(44)).apply { leftMargin = dp(8) })
        val close = iconOnlyButton(ctx, "chevron-down", "关闭预览", iconDp = 20)
        close.setOnClickListener { hide(); onClose() }
        head.addView(close, LinearLayout.LayoutParams(dp(44), dp(44)).apply { leftMargin = dp(8) })
        col.addView(head)
        body.apply {
            textSize = 15.5f; setTextColor(IslandColors.TEXT); setLineSpacing(0f, 1.35f)
            setTextIsSelectable(true); setPadding(0, dp(10), 0, dp(20))
        }
        val scroll = ScrollView(ctx).apply { addView(body) }
        col.addView(scroll, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        image.apply {
            scaleType = ImageView.ScaleType.FIT_CENTER; visibility = GONE
            contentDescription = "文件预览图"
        }
        col.addView(image, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        video.visibility = GONE
        col.addView(video, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        addView(col, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        visibility = GONE
    }

    private fun reset(name: String) {
        title.text = name
        body.visibility = VISIBLE; image.visibility = GONE
        try { video.stopPlayback() } catch (ignored: Exception) {}
        video.visibility = GONE
        visibility = VISIBLE; bringToFront()
    }
    fun show(name: String, md: String) {
        reset(name); body.text = MdRender.render(md.take(512_000))
    }
    fun showText(name: String, text: String) {
        reset(name); body.text = text.take(512_000)
    }
    fun showImage(name: String, bmp: android.graphics.Bitmap, note: String = "") {
        reset(name); body.visibility = GONE
        image.setImageBitmap(bmp); image.visibility = VISIBLE
        if (note.isNotEmpty()) { body.visibility = VISIBLE; body.text = note }
    }
    fun showVideo(name: String, file: java.io.File) {
        reset(name); body.visibility = GONE; video.visibility = VISIBLE
        video.setVideoPath(file.absolutePath)
        video.setOnPreparedListener { it.isLooping = false }
        video.start()
    }
    fun showInfo(name: String, info: String) { reset(name); body.text = info }
    fun hide() {
        try { video.stopPlayback() } catch (ignored: Exception) {}
        visibility = GONE
    }
}
