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

/** 预览层：盖在长按页上，标题+渲染正文+下载/关闭，命中≥44。 */
class MdPreviewView(ctx: Context) : FrameLayout(ctx) {
    private val title = TextView(ctx)
    private val body = TextView(ctx)
    var onDownload: () -> Unit = {}
    var onClose: () -> Unit = {}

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
        val dl = iconOnlyButton(ctx, "download", "下载到 Download 文件夹",
            IslandColors.YELLOW, Color.BLACK, iconDp = 22, stroke = 0)
        dl.setOnClickListener { onDownload() }
        head.addView(dl, LinearLayout.LayoutParams(dp(44), dp(44)))
        val close = iconOnlyButton(ctx, "chevron-down", "关闭预览", iconDp = 20)
        close.setOnClickListener { onClose() }
        head.addView(close, LinearLayout.LayoutParams(dp(44), dp(44)).apply { leftMargin = dp(8) })
        col.addView(head)
        body.apply {
            textSize = 15.5f; setTextColor(IslandColors.TEXT); setLineSpacing(0f, 1.35f)
            setTextIsSelectable(true); setPadding(0, dp(10), 0, dp(20))
        }
        val scroll = ScrollView(ctx).apply { addView(body) }
        col.addView(scroll, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        addView(col, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        visibility = GONE
    }

    fun show(name: String, md: String) {
        title.text = name
        body.text = MdRender.render(md.take(512_000))
        visibility = VISIBLE
        bringToFront()
    }
    fun hide() { visibility = GONE }
}
