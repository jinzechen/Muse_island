package io.github.jinzechen.museisland

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 日志页（ ，见 送达与日志/4-工程实施报告 第五段）。
 *
 * 用户原话是要「一键发到会话，不然口述表达不清楚」。主路走系统分享：
 * ACTION_SEND 带日志文件，分享面板里点 Muse 就真进会话，不依赖官网
 * 输入框（日志就是查 no-composer 的，不能让日志自己死在 no-composer 上）、
 * 不依赖服务器、通话断没断都不影响。复制最近一小时留兜底。
 *
 * 视觉过苹果设计仓库标准、三色：中性灰阶是全部背景和文字（纯黑底、
 * 1C1C1E 分组、EBEBF5 主字、98989F 次字），强调黄只给「发到会话」一颗，
 * 红只属于挂断、这里一颗都没有。级别靠「警告」两个字和明暗分，不画
 * 彩色圆点——反馈不许只靠颜色传（feedback.md）。一行一条、人话在前、
 * 技术字段点开才有；顶部一句人话写清记什么不记什么，清空就在手边
 * （privacy.md：对收集什么保持透明）。
 *
 * 入口：长按页头行的时间线图标拉起这个 Activity（接法见交接文件）。
 * 导出包在点发送那一刻截断，开头是版本、机型、当前状态快照，然后
 * 崩溃记录，最后时间线。
 */
class LogViewerActivity : Activity() {

    private class Row(val at: Long, val time: String, val warn: Boolean,
                      val cat: String, val text: String, val raw: String)

    private var all: List<Row> = emptyList()
    private var shown: List<Row> = emptyList()
    private var filter = "全部"
    private var query = ""
    private val expanded = HashSet<String>()
    private lateinit var list: ListView
    private lateinit var adapter: Adapter
    private lateinit var countLine: TextView
    private class Chip(val name: String, val icon: String, val root: LinearLayout,
                       val iconView: View, val textView: TextView)
    private val chipViews = ArrayList<Chip>()
    private var chipScrollRef: HorizontalScrollView? = null

    private fun dp(n: Int): Int = (n * resources.displayMetrics.density).toInt()
    private fun bg(color: Int, radius: Int, stroke: Int = 0): GradientDrawable {
        val d = GradientDrawable()
        d.setColor(color); d.cornerRadius = dp(radius).toFloat()
        if (stroke != 0) d.setStroke(1, stroke)
        return d
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        RunLog.init(this)
        live = java.lang.ref.WeakReference(this)
        guard.tryOpen()   // 状态机开的已经记过账，直接拉起的在这里补记
        RunLog.i("按钮", "你打开了日志页 | 通话=" + IslandState.inCallNow)
        window.statusBarColor = Color.BLACK
        window.navigationBarColor = Color.BLACK

        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(Color.BLACK)
        root.setPadding(dp(20), dp(18), dp(20), dp(12))

        // 顶行纯图标（）：返回一颗，右边分享。筛选排在搜索下面，
        // 标题字删了——这页是什么，图标和日志本身说得清
        val titleRow = LinearLayout(this)
        titleRow.orientation = LinearLayout.HORIZONTAL
        titleRow.gravity = Gravity.CENTER_VERTICAL
        val close = iconOnlyButton(this, "chevron-left", "关闭日志，回长按页",
            0xFF1C1C1E.toInt(), 0xFFEBEBF5.toInt(), iconDp = 22)
        close.setOnClickListener { finish() }
        titleRow.addView(close, LinearLayout.LayoutParams(dp(48), dp(48)))
        titleRow.addView(TextView(this).apply {
            text = "运行日志"; textSize = 20f; setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD; setPadding(dp(14), 0, 0, 0)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        val shareTop = iconOnlyButton(this, "share", "把日志发到会话",
            0xFF1C1C1E.toInt(), 0xFFEBEBF5.toInt(), iconDp = 22)
        shareTop.setOnClickListener { pickRange() }
        titleRow.addView(shareTop, LinearLayout.LayoutParams(dp(48), dp(48)))
        root.addView(titleRow)

        val privacy = TextView(this)
        privacy.text = "这里记你点了什么、我当时什么状态、哪一步没响应。不记你说的话、" +
            "屏幕上的字、文件名，密码和验证码永远不进日志。"
        privacy.textSize = 13f; privacy.setTextColor(0xFF98989F.toInt())
        privacy.setLineSpacing(0f, 1.3f)
        privacy.setPadding(0, dp(6), 0, dp(4))
        root.addView(privacy)

        if (RunLog.lastCrashText.isNotEmpty()) {
            val crash = TextView(this)
            crash.text = "上次崩过一次：" + RunLog.lastCrashText.take(120) +
                "。发日志时崩溃记录会一起带上。"
            crash.textSize = 13f; crash.setTextColor(0xFFEBEBF5.toInt())
            crash.background = bg(0xFF1C1C1E.toInt(), 14, 0x1FFFFFFF)
            crash.setPadding(dp(14), dp(10), dp(14), dp(10))
            crash.setLineSpacing(0f, 1.3f)
            val lp = LinearLayout.LayoutParams(-1, -2); lp.topMargin = dp(8)
            root.addView(crash, lp)
        }

        val search = EditText(this)
        search.hint = "搜关键词，比如 接通 / 排队 / 探针"
        search.textSize = 15f
        search.setTextColor(0xFFEBEBF5.toInt()); search.setHintTextColor(0xFF636366.toInt())
        search.background = bg(0xFF1C1C1E.toInt(), 12)
        search.setPadding(dp(14), dp(10), dp(14), dp(10))
        search.isSingleLine = true
        search.contentDescription = "搜日志关键词"
        search.setCompoundDrawablesWithIntrinsicBounds(
            LineIcon("search", 0xFF98989F.toInt(), dp(18), 1.6f * resources.displayMetrics.density),
            null, null, null)
        search.compoundDrawablePadding = dp(8)
        val slp = LinearLayout.LayoutParams(-1, -2); slp.topMargin = dp(12)
        root.addView(search, slp)
        search.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(e: Editable?) { query = e?.toString()?.trim() ?: ""; applyFilter(false) }
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        })

        val chips = LinearLayout(this)
        chips.orientation = LinearLayout.HORIZONTAL
        // 筛选纯图标：全部时间线、出错三角、通话话筒、送达上箭头、地球、
        // 点按、太阳、眼睛、闪电。名字全在 contentDescription 里
        val filterIcons = listOf(
            "全部" to "log", "只看出错" to "warning", "通话" to "phone",
            "送达" to "send", "网页" to "globe", "按钮" to "tap",
            "唤醒" to "wake", "分析" to "eye-screen", "崩溃" to "crash")
        for ((name, icon) in filterIcons) {
            // 图标加名字的一颗胶囊:符号不够用,靠字认(用户 )
            val iconView = View(this)
            val textView = TextView(this).apply {
                text = name; textSize = 14f; maxLines = 1; setPadding(dp(7), 0, 0, 0)
            }
            val chip = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(10), dp(16), dp(10)); minimumHeight = dp(44)
                contentDescription = "只看" + name + "的日志"
                addView(iconView, LinearLayout.LayoutParams(dp(19), dp(19)))
                addView(textView)
                setOnClickListener { filter = name; paintChips(); applyFilter(false) }
            }
            chips.addView(chip, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(8) })
            chipViews.add(Chip(name, icon, chip, iconView, textView))
        }
        chips.addView(View(this), LinearLayout.LayoutParams(dp(28), 1))   // 尾部留白,滑到底看得见
        val chipScroll = HorizontalScrollView(this)
        chipScrollRef = chipScroll
        chipScroll.isHorizontalScrollBarEnabled = false
        // 右边渐隐暗示还能横滑,不是切掉一半装没事
        chipScroll.isHorizontalFadingEdgeEnabled = true
        chipScroll.setFadingEdgeLength(dp(36))
        chipScroll.addView(chips)
        val clp = LinearLayout.LayoutParams(-1, -2); clp.topMargin = dp(12); clp.bottomMargin = dp(4)
        root.addView(chipScroll, clp)
        paintChips()

        countLine = TextView(this)
        countLine.textSize = 12f; countLine.setTextColor(0xFF636366.toInt())
        countLine.setPadding(0, dp(4), 0, dp(6))
        root.addView(countLine)

        list = ListView(this)
        list.divider = null; list.dividerHeight = 0
        list.setBackgroundColor(Color.BLACK)
        list.isVerticalScrollBarEnabled = false
        // 滚到末尾时顶上那行是半截,渐隐说清这是滚动位置不是被压住
        list.setPadding(0, dp(6), 0, dp(6)); list.clipToPadding = false
        list.isVerticalFadingEdgeEnabled = true; list.setFadingEdgeLength(dp(28))
        adapter = Adapter()
        list.adapter = adapter
        root.addView(list, LinearLayout.LayoutParams(-1, 0, 1f))

        // 底部一排圆钮：发到会话是黄的主动作，复制/探针/刷新/清空全灰。
        // 清空是用户原有那颗（亲手点的，带确认弹窗），实施没新加清日志
        val second = LinearLayout(this)
        second.orientation = LinearLayout.HORIZONTAL
        second.gravity = Gravity.CENTER
        fun round(icon: String, desc: String, main: Boolean = false,
                  text: String = "", fn: () -> Unit) {
            val col = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
                setOnClickListener { fn() }
            }
            val btn = iconOnlyButton(this, icon, desc,
                if (main) 0xFFFFD60A.toInt() else 0xFF1C1C1E.toInt(),
                if (main) Color.BLACK else 0xFFEBEBF5.toInt(),
                iconDp = 22, stroke = if (main) 0 else IslandColors.BORDER_SOFT)
            btn.setOnClickListener { fn() }
            col.addView(btn, LinearLayout.LayoutParams(dp(52), dp(52)))
            col.addView(TextView(this).apply {
                this.text = text; textSize = 11.5f; gravity = Gravity.CENTER
                setTextColor(0xFF98989F.toInt()); maxLines = 1; setPadding(0, dp(4), 0, 0)
            })
            second.addView(col, LinearLayout.LayoutParams(0, -2, 1f))
        }
        round("share", "把日志发到会话", main = true, text = "发到会话") { pickRange() }
        round("copy", "复制最近一小时的日志", text = "复制") { copyRecent() }
        round("camera", "拍一张页面探针", text = "探针") {
            WebCapsule.get(this).runDiag("你手动点的")
            SendQueue.runDiag("manual", force = true)   // composer 真身那份一起拍
            RunLog.i("按钮", "你在日志页点了拍页面探针")
            Toast.makeText(this, "探针拍好了，几秒后刷新这页就能看到", Toast.LENGTH_SHORT).show()
            list.postDelayed({ load() }, 2500)
        }
        round("retry", "刷新日志", text = "刷新") { load() }
        round("trash", "清空日志，要再确认一次", text = "清空") { confirmClear() }
        val blp = LinearLayout.LayoutParams(-1, -2); blp.topMargin = dp(10)
        root.addView(second, blp)

        setContentView(root)
        load()
    }

    private fun paintChips() {
        for (c in chipViews) {
            val on = c.name == filter
            c.root.background = rippleOf(roundedBg(
                if (on) 0xFFFFD60A.toInt() else 0xFF1C1C1E.toInt(), dp(999).toFloat(),
                if (on) 0 else 0x1FFFFFFF, 1))
            val fg = if (on) Color.BLACK else 0xFFEBEBF5.toInt()
            c.iconView.background = LineIcon(c.icon, fg, dp(19),
                1.6f * resources.displayMetrics.density,
                if (on) Color.BLACK else IslandColors.YELLOW)
            c.textView.setTextColor(fg)
            c.root.contentDescription = (if (on) "正在看" else "只看") + c.name + "的日志"
        }
        // 选中项自动滚进视野,不留在屏外
        chipScrollRef?.post {
            val sel = chipViews.firstOrNull { it.name == filter }?.root ?: return@post
            val sc = chipScrollRef ?: return@post
            if (sel.left < sc.scrollX || sel.right > sc.scrollX + sc.width)
                sc.smoothScrollTo(maxOf(0, sel.left - dp(20)), 0)
        }
    }

    private val lineRx = Regex(
        """^(\d{4}-\d{2}-\d{2}) (\d{2}:\d{2}:\d{2})\.(\d{3}) \+\d+ (信息|警告) (\S+) \| (.*)$""")
    private val parseFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)

    private fun logFiles(): List<File> =
        (RunLog.logDir(this).listFiles()?.filter { it.name.startsWith("run-") } ?: emptyList())
            .sortedBy { it.name }

    private fun load() {
        countLine.text = "正在读日志…"
        Thread {
            RunLog.flushSync()
            val rows = ArrayList<Row>()
            var bytes = 0L
            for (f in logFiles()) {
                bytes += f.length()
                try {
                    f.forEachLine { raw ->
                        val m = lineRx.find(raw)
                        if (m != null) {
                            val at = try {
                                parseFmt.parse(m.groupValues[1] + " " + m.groupValues[2] +
                                    "." + m.groupValues[3])?.time ?: 0L
                            } catch (e: Exception) { 0L }
                            rows.add(Row(at, m.groupValues[2], m.groupValues[4] == "警告",
                                m.groupValues[5], m.groupValues[6], raw))
                        } else if (raw.isNotBlank()) {
                            rows.add(Row(0, "", false, "系统", raw, raw))
                        }
                    }
                } catch (ignored: Exception) {}
            }
            val capped = if (rows.size > 30000) rows.subList(rows.size - 30000, rows.size) else rows
            runOnUiThread {
                all = capped
                countLine.tag = bytes
                applyFilter(true)
            }
        }.start()
    }

    private fun applyFilter(scrollEnd: Boolean) {
        shown = all.filter { r ->
            (when (filter) {
                "全部" -> true
                "只看出错" -> r.warn
                else -> r.cat == filter
            }) && (query.isEmpty() || r.raw.contains(query, true))
        }
        adapter.notifyDataSetChanged()
        val kb = ((countLine.tag as? Long) ?: 0L) / 1024
        countLine.text = if (shown.size == all.size)
            "共 " + all.size + " 行，占 " + kb + " KB，点一行看技术字段"
        else "筛出 " + shown.size + " 行（共 " + all.size + " 行）"
        if (scrollEnd && shown.isNotEmpty()) list.setSelection(shown.size - 1)
    }

    private inner class Adapter : BaseAdapter() {
        override fun getCount() = shown.size
        override fun getItem(i: Int) = shown[i]
        override fun getItemId(i: Int) = i.toLong()
        override fun getView(i: Int, convert: View?, parent: ViewGroup): View {
            val r = shown[i]
            val box = (convert as? LinearLayout) ?: LinearLayout(this@LogViewerActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(2), dp(7), dp(2), dp(7))
                val top = LinearLayout(this@LogViewerActivity)
                top.orientation = LinearLayout.HORIZONTAL
                top.tag = "top"
                val time = TextView(this@LogViewerActivity); time.tag = "time"
                time.textSize = 13f; time.setTextColor(0xFF636366.toInt())
                time.typeface = Typeface.MONOSPACE
                top.addView(time, LinearLayout.LayoutParams(dp(72), -2))
                val body = TextView(this@LogViewerActivity); body.tag = "body"
                body.textSize = 15f; body.setLineSpacing(0f, 1.3f)
                top.addView(body, LinearLayout.LayoutParams(0, -2, 1f))
                addView(top)
                val tech = TextView(this@LogViewerActivity); tech.tag = "tech"
                tech.textSize = 11f; tech.setTextColor(0xFF98989F.toInt())
                tech.typeface = Typeface.MONOSPACE
                tech.setPadding(dp(72), dp(4), 0, 0)
                addView(tech)
            }
            val top = box.findViewWithTag<LinearLayout>("top")
            top.findViewWithTag<TextView>("time").text = r.time
            val body = top.findViewWithTag<TextView>("body")
            // 人话在前：类别做次要前缀，警告靠字和明暗，技术字段（| 之后）收起
            val human = r.text.substringBefore(" | ")
            body.text = (if (r.warn) "警告 · " else "") + r.cat + "　" + human
            body.setTextColor(if (r.warn) 0xFFEBEBF5.toInt() else 0xFFC7C7CC.toInt())
            val tech = box.findViewWithTag<TextView>("tech")
            val open = expanded.contains(r.raw)
            tech.visibility = if (open) View.VISIBLE else View.GONE
            if (open) tech.text = r.raw
            box.setOnClickListener {
                if (open) expanded.remove(r.raw) else expanded.add(r.raw)
                adapter.notifyDataSetChanged()
            }
            return box
        }
    }

    // ---- 导出 ----

    private fun pickRange() {
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("发多少日志")
            .setItems(arrayOf("最近一小时（够查刚出的事）", "今天", "全部（最多七天）")) { _, which ->
                val now = System.currentTimeMillis()
                val from = when (which) {
                    0 -> now - 3600_000L
                    1 -> {
                        val c = java.util.Calendar.getInstance()
                        c.set(java.util.Calendar.HOUR_OF_DAY, 0); c.set(java.util.Calendar.MINUTE, 0)
                        c.set(java.util.Calendar.SECOND, 0); c.timeInMillis
                    }
                    else -> 0L
                }
                share(from, arrayOf("最近一小时", "今天", "全部")[which])
            }
            .setNegativeButton("算了", null)
            .show()
    }

    /** 日志包：点发送那一刻截断。包头是版本/机型/当前快照，然后崩溃，最后时间线。 */
    private fun buildPackage(from: Long, label: String): File {
        RunLog.flushSync()
        val cutAt = System.currentTimeMillis()
        val wc = WebCapsule.get(this)
        var ver = "?"
        try {
            val pi = packageManager.getPackageInfo(packageName, 0)
            val code = if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode else pi.versionCode.toLong()
            ver = (pi.versionName ?: "?") + " (" + code + ") 包=" +
                File(applicationInfo.sourceDir).length() + "B"
        } catch (ignored: Exception) {}
        val sb = StringBuilder()
        sb.append("Muse Island 运行日志 · ").append(label).append('\n')
        sb.append("导出时刻 ").append(SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(cutAt)))
            .append("（这之后的日志不进这个包）\n")
        sb.append("版本 ").append(ver).append(" · ").append(Build.MANUFACTURER).append(' ')
            .append(Build.MODEL).append(" · Android ").append(Build.VERSION.RELEASE).append('\n')
        sb.append("现在的状态：通话=").append(if (IslandState.inCallNow) "通话中" else wc.callStageName())
            .append(" 网页=").append(wc.pageHealthReason())
            .append(" 长按页开着=").append(AssistantSession.showing)
            .append(" 官网状态=").append(IslandState.officialText.take(26))
        if (wc.callFailureText().isNotEmpty()) sb.append("\n通话失败说明：").append(wc.callFailureText())
        if (RunLog.lastCrashText.isNotEmpty()) sb.append("\n上次崩溃：").append(RunLog.lastCrashText)
        sb.append("\n这里不含对话正文、屏幕文字、文件名和任何密码验证码。\n")

        val crashes = (RunLog.logDir(this).listFiles()
            ?.filter { it.name.startsWith("crash-") && it.name.endsWith(".log") } ?: emptyList())
            .sortedByDescending { it.lastModified() }
        for (c in crashes.take(2)) {
            if (from > 0 && c.lastModified() < from - 3600_000L) continue
            sb.append("\n===== 崩溃记录 ").append(c.name).append(" =====\n")
            try { sb.append(c.readText().take(12000)) } catch (ignored: Exception) {}
        }

        val rows = all.filter { it.at == 0L || (it.at in from..cutAt) }
        val warns = rows.count { it.warn }
        sb.append("\n===== 时间线 ").append(rows.size).append(" 行，其中警告 ")
            .append(warns).append(" 行 =====\n")
        for (r in rows) sb.append(r.raw).append('\n')

        val name = "MuseIsland日志-" + SimpleDateFormat("MMdd-HHmm", Locale.US).format(Date(cutAt)) + ".txt"
        val f = File(RunLog.logDir(this), name)
        f.writeText(sb.toString())
        return f
    }

    private fun share(from: Long, label: String) {
        Thread {
            try {
                val f = buildPackage(from, label)
                RunLog.i("按钮", "你点了发日志到会话（" + label + "，" + f.length() / 1024 + "KB）")
                runOnUiThread {
                    val uri = LogFileProvider.uriFor(f.name)
                    val i = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        putExtra(Intent.EXTRA_SUBJECT, "Muse Island 运行日志 · " + label)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        clipData = ClipData.newUri(contentResolver, "MuseIsland日志", uri)
                    }
                    try {
                        startActivity(Intent.createChooser(i, "把日志发到哪"))
                    } catch (e: Exception) {
                        Toast.makeText(this, "分享面板没拉起来，日志还在，你先复制最近一小时",
                            Toast.LENGTH_LONG).show()
                    }
                }
            } catch (e: Exception) {
                RunLog.w("系统", "日志包没打成：" + (e.message ?: e.javaClass.simpleName))
                runOnUiThread {
                    Toast.makeText(this, "日志包没打成，日志一条没丢，你再点一次", Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    private fun copyRecent() {
        Thread {
            val f = buildPackage(System.currentTimeMillis() - 3600_000L, "最近一小时")
            val text = try { f.readText().take(180000) } catch (e: Exception) { "" }
            runOnUiThread {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("MuseIsland日志", text))
                RunLog.i("按钮", "你复制了最近一小时的日志（" + text.length + " 字）")
                Toast.makeText(this, "最近一小时的日志复制好了，粘到会话里就行", Toast.LENGTH_SHORT).show()
            }
        }.start()
    }

    override fun onResume() {
        super.onResume(); Surface.machine.reportAppPage(AppPage.LOG, true)
    }
    override fun onPause() {
        Surface.machine.reportAppPage(AppPage.LOG, false); super.onPause()
    }
    override fun onDestroy() {
        if (live?.get() === this) live = null
        guard.closed()
        // 用户关的（返回/关闭）才回长按页。系统回收、或状态机已经把我关掉
        // 去了别的状态，这里都不许乱叫会话。离开是关闭页面，日志文件不动，
        // 再点日志重新打开读文件
        if (isFinishing && Surface.current == SurfaceState.LOG) {
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                if (Surface.current != SurfaceState.LOG) return@postDelayed
                val svc = IslandVoiceInteractionService.instance
                val ok = try {
                    svc?.showSession(Bundle().apply {
                        putString(FilePickerActivity.KEY_RESTORE, RESTORE_LOG)
                    }, 0); svc != null
                } catch (e: Exception) { false }
                if (!ok) {
                    RunLog.w("唤醒", "日志关了但助理服务没绑上，先落岛上，长按能回来")
                    Surface.go(SurfaceState.ISLAND, "日志恢复失败")
                }
            }, 200)
        }
        super.onDestroy()
    }

    companion object {
        const val RESTORE_LOG = "log-page"
        /** 单实例守卫（连点五次只有一个；状态机同状态忽略是第一道闸）。 */
        val guard = SinglePageGuard()
        @Volatile private var live: java.lang.ref.WeakReference<LogViewerActivity>? = null

        /** 状态机离开日志态时关页面。关的是页面，文件和内容都不动。 */
        fun closeFromSurface(why: String) {
            val a = live?.get()
            if (a == null) { guard.closed(); return }
            RunLog.i("按钮", "状态机离开日志态，关闭日志页面（文件不动） | why=" + why)
            try { a.finish() } catch (ignored: Exception) { guard.closed() }
        }
    }

    private fun confirmClear() {
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("清空日志")
            .setMessage("运行日志和崩溃记录一起删，删了就查不回来了。要发给助手的话先发再清。")
            .setPositiveButton("清空") { _, _ -> RunLog.clear(this); load() }
            .setNegativeButton("先留着", null)
            .show()
    }
}
