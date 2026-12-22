package io.github.jinzechen.museisland

import android.app.Activity
import android.app.NotificationManager
import android.app.role.RoleManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files

/**
 * 主页。上面是图案槽（和岛上同一个视图、同一份来源，点它选图案），
 * 中间一条玻璃是全部状态（岛、录音、通话、连接），大钮是通话，
 * 下面是入口格。权限和一次性设置收进右上齿轮；「图案来源」是必选项，
 * 排在设置第一行，没选过时主页一打开就递到面前。
 */
class MainActivity : Activity() {
    private var status: TextView? = null
    private var hero: IslandAvatarView? = null
    private var artworkHint: TextView? = null
    private var healthBox: LinearLayout? = null
    private var actionBox: LinearLayout? = null
    private var shownKey = ""
    private var glassShownKey = ""
    private var statusGlass: LinearLayout? = null
    private var gearOpen = false
    private var gearBtn: Button? = null
    private var settingsLayer: android.widget.FrameLayout? = null
    private var healthCurrentRow: LinearLayout? = null
    private var healthInRow = 0
    private val h = android.os.Handler(android.os.Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() { refresh(); h.postDelayed(this, 1000) }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
    private fun bg(color: Int, r: Int): GradientDrawable =
            GradientDrawable().apply { setColor(color); cornerRadius = dp(r).toFloat() }
    private fun ripple(base: GradientDrawable): RippleDrawable =
            RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), base, null)
    private fun label(text: String, size: Float, color: Int, bold: Boolean = false): TextView =
            TextView(this).apply {
                this.text = text
                textSize = size
                setTextColor(color)
                if (bold) typeface = Typeface.DEFAULT_BOLD
            }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(32))
            setBackgroundColor(0xFF000000.toInt())
        }
        // 右上齿轮：权限、登录、导入这种一次性东西收在这里
        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        top.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        val gear = iconOnlyButton(this, "gear", "权限和设置",
            0xFF1C1C1E.toInt(), 0xFFEBEBF5.toInt(), iconDp = 22)
        gearBtn = gear
        gear.setOnClickListener { setSettingsOpen(!gearOpen) }
        top.addView(gear, LinearLayout.LayoutParams(dp(48), dp(48)))
        root.addView(top)

        // 图案槽和岛上是同一个视图、同一份来源。点它就是选图案,
        // 没选过的人不用先学会齿轮在哪儿
        val avatar = IslandAvatarView(this)
        hero = avatar
        avatar.contentDescription = "灵动岛图案,点这里选图案来源"
        avatar.isClickable = true
        avatar.setOnClickListener {
            AvatarSourcePicker.show(this) { refreshArtwork(); buildHealth() }
        }
        avatar.setClip(AvatarClip.IDLE)
        root.addView(avatar, LinearLayout.LayoutParams(dp(216), dp(216)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
        })
        artworkHint = label("", 13f, IslandColors.YELLOW).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, 0)
            visibility = View.GONE
        }
        root.addView(artworkHint)

        // 状态玻璃：岛/录音/通话/连接，黄点亮着就是在（refresh 现搭）
        val glass = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = roundedBg(0xFF1C1C1E.toInt(), dp(24).toFloat(),
                IslandColors.BORDER_SOFT, 1)
            setPadding(dp(10), dp(12), dp(10), dp(10))
        }
        statusGlass = glass
        root.addView(glass, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(88)).apply { topMargin = dp(6) })

        // 状态文字从简：就一句，控件不带字，状态展示留这一行
        status = label("", 14f, 0xFF98989F.toInt()).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, dp(14))
        }
        root.addView(status)

        // 黄大钮是通话（），只有话筒
        val call = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER
            background = rippleOf(roundedBg(IslandColors.YELLOW, dp(999).toFloat()))
            contentDescription = "开始语音通话"
            addView(View(this@MainActivity).apply {
                background = LineIcon("phone", android.graphics.Color.BLACK, dp(27),
                    1.7f * resources.displayMetrics.density, android.graphics.Color.BLACK)
            }, LinearLayout.LayoutParams(dp(27), dp(27)))
            addView(label("开始通话", 17f, android.graphics.Color.BLACK, bold = true).apply {
                setPadding(dp(10), 0, 0, 0)
            })
        }
        call.setOnClickListener {
            requestPerms()
            startActivity(Intent(this, TalkActivity::class.java))
        }
        root.addView(call, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(68)))

        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        actionBox = box
        root.addView(box, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(18) })

        healthBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        val scroll = ScrollView(this).apply {
            setBackgroundColor(0xFF000000.toInt())
            addView(root)
        }
        // 设置是独立一层(用户:点齿轮什么都没变,「那个图标
        // 是假的」——旧版权限区在滚动页最底部,点了不滚、没反馈,屏上
        // 确实什么都没发生)。现在点齿轮当场升起底部设置层,暗底点哪
        // 儿都关,齿轮本身变黄表示开着
        val frame = android.widget.FrameLayout(this)
        frame.addView(scroll, android.widget.FrameLayout.LayoutParams(-1, -1))
        val layer = android.widget.FrameLayout(this).apply {
            setBackgroundColor(0x99000000.toInt())
            visibility = View.GONE
            isClickable = true
            setOnClickListener { setSettingsOpen(false) }
        }
        val sheet = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(0xFF1C1C1E.toInt(), dp(28).toFloat(),
                IslandColors.BORDER_SOFT, 1)
            setPadding(dp(20), dp(10), dp(20), dp(28))
            isClickable = true   // 点层里不关,只有暗底和收起钮关
        }
        sheet.addView(View(this).apply {
            background = roundedBg(0xFF48484C.toInt(), dp(3).toFloat())
        }, LinearLayout.LayoutParams(dp(38), dp(5)).apply {
            gravity = Gravity.CENTER_HORIZONTAL; bottomMargin = dp(14)
        })
        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        }
        titleRow.addView(label("权限和设置", AppleTokens.TITLE3, 0xFFFFFFFF.toInt(), bold = true),
            LinearLayout.LayoutParams(0, -2, 1f))
        val close = iconOnlyButton(this, "chevron-down", "关闭设置",
            0xFF2C2C2E.toInt(), 0xFFEBEBF5.toInt(), iconDp = 20)
        close.setOnClickListener { setSettingsOpen(false) }
        titleRow.addView(close, LinearLayout.LayoutParams(dp(44), dp(44)))
        sheet.addView(titleRow)
        sheet.addView(label("每一项都写清了,没就绪的点那一行去系统设置", 13f, 0xFF98989F.toInt()).apply {
            setPadding(0, dp(4), 0, dp(16))
        })
        sheet.addView(ScrollView(this).apply {
            isVerticalScrollBarEnabled = false; addView(healthBox)
        }, LinearLayout.LayoutParams(-1, minOf(dp(560), (resources.displayMetrics.heightPixels * 0.66f).toInt())))
        layer.addView(sheet, android.widget.FrameLayout.LayoutParams(
            -1, -2, Gravity.BOTTOM).apply { leftMargin = dp(8); rightMargin = dp(8); bottomMargin = dp(8) })
        settingsLayer = layer
        frame.addView(layer, android.widget.FrameLayout.LayoutParams(-1, -1))
        setContentView(frame)
        refresh()
        refreshArtwork()
        // 图案来源是必选项:没选过就当场递到面前。可以关掉,关掉之后
        // 主页和岛上都留着提示,图案先用现画的默认小岛,不空白
        if (AvatarSource.kind(this) == AvatarSourceKind.UNSET) {
            frame.post { AvatarSourcePicker.show(this) { refreshArtwork(); buildHealth() } }
        }
    }

    /** 图案槽和它下面那句提示,跟设置里的选择对账。 */
    private fun refreshArtwork() {
        hero?.refreshSource()
        val hint = AvatarSource.hint(this)
        artworkHint?.let {
            it.text = hint ?: ""
            it.visibility = if (hint == null) View.GONE else View.VISIBLE
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (AvatarSourcePicker.handleResult(this, requestCode, resultCode, data) {
                refreshArtwork(); buildHealth()
            }) return
        super.onActivityResult(requestCode, resultCode, data)
    }

    /** 齿轮开/关:设置层升起/落下,齿轮变黄/回暗,状态一眼看得出。 */
    private fun setSettingsOpen(open: Boolean) {
        gearOpen = open
        val layer = settingsLayer ?: return
        val sheet = layer.getChildAt(0)
        gearBtn?.let { g ->
            g.background = rippleOf(roundedBg(
                if (open) IslandColors.YELLOW else 0xFF1C1C1E.toInt(),
                dp(999).toFloat(), if (open) 0 else IslandColors.BORDER_SOFT, 1))
            setButtonIcon(g, "gear",
                if (open) android.graphics.Color.BLACK else 0xFFEBEBF5.toInt(), 22)
            g.contentDescription = if (open) "权限和设置,开着,点这里关闭" else "权限和设置"
            g.animate().rotation(if (open) 40f else 0f).setDuration(260).start()
        }
        if (open) {
            buildHealth()   // 每次打开现查权限,不拿上次的旧状态糊弄
            layer.visibility = View.VISIBLE
            layer.alpha = 0f; layer.animate().alpha(1f).setDuration(180).start()
            sheet.translationY = dp(60).toFloat()
            sheet.animate().translationY(0f).setDuration(300)
                .setInterpolator(android.view.animation.DecelerateInterpolator(1.6f)).start()
        } else {
            sheet.animate().translationY(dp(60).toFloat()).setDuration(200).start()
            layer.animate().alpha(0f).setDuration(180)
                .withEndAction { if (!gearOpen) layer.visibility = View.GONE }.start()
        }
    }

    /** 图标格:图标居中加两三个字的标签,有状态的再带一颗点。
     *  零文字只守长按页和坞;App 本体里符号不够用,靠短标签说清
     *  (用户)。整格都是触摸区。 */
    private fun tile(icon: String, desc: String, dot: Boolean? = null,
                     dim: Boolean = false, text: String = "", act: (() -> Unit)? = null): View {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            background = rippleOf(roundedBg(0xFF1C1C1E.toInt(), dp(22).toFloat(),
                IslandColors.BORDER_SOFT, 1))
            contentDescription = desc
            if (act != null) setOnClickListener { act() }
        }
        col.addView(View(this).apply {
            background = LineIcon(icon,
                if (dim) 0xFF98989F.toInt() else 0xFFEBEBF5.toInt(),
                dp(27), 1.7f * resources.displayMetrics.density)
        }, LinearLayout.LayoutParams(dp(27), dp(27)))
        if (text.isNotEmpty()) col.addView(
            label(text, AppleTokens.SUBHEAD, if (dim) 0xFF98989F.toInt() else 0xFFEBEBF5.toInt()).apply {
                gravity = Gravity.CENTER; maxLines = 1
            }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(5) })
        if (dot != null) col.addView(View(this).apply {
            background = roundedBg(
                if (dot) IslandColors.YELLOW else 0xFF48484C.toInt(), dp(4).toFloat())
        }, LinearLayout.LayoutParams(dp(7), dp(7)).apply { topMargin = dp(5) })
        return col
    }

    /** 把格子三列排进容器。 */
    private fun gridInto(box: LinearLayout, tiles: List<View>, cols: Int = 3, h: Int = 84) {
        var row: LinearLayout? = null
        for ((i, t) in tiles.withIndex()) {
            if (i % cols == 0) {
                row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                box.addView(row, LinearLayout.LayoutParams(-1, dp(h)).apply {
                    if (i > 0) topMargin = dp(12)
                })
            }
            row?.addView(t, LinearLayout.LayoutParams(0, dp(h), 1f).apply {
                if (i % cols > 0) leftMargin = dp(12)
            })
        }
        // 末行补空位，格子不许被拉宽
        val rest = (cols - tiles.size % cols) % cols
        repeat(rest) { row?.addView(View(this), LinearLayout.LayoutParams(0, dp(h), 1f).apply {
            leftMargin = dp(12) }) }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (gearOpen) setSettingsOpen(false) else super.onBackPressed()
    }

    override fun onResume() {
        super.onResume()
        Surface.machine.reportAppPage(AppPage.HOME, true)
        buildHealth()
        refresh()
        refreshArtwork()
        h.removeCallbacks(tick); h.postDelayed(tick, 1000)
    }

    override fun onPause() {
        h.removeCallbacks(tick)
        Surface.machine.reportAppPage(AppPage.HOME, false)
        super.onPause()
    }

    /**
     * 一个状态源：GuardState 那份快照。文案、录音格、按钮全从它算，
     * 点完按钮也不自己编一句话报喜，等服务把新快照发回来（tick 一秒
     * 一轮，动作处理完服务立刻 publish）。没快照就是服务还没在这个
     * 进程里跑过，按没守护显示，不读 status.txt 猜。
     */
    private fun refresh() {
        val snap = GuardState.snapshot
        status?.text = snap?.line() ?: "还没开始守护"
        val key = if (snap == null) "none" else
            listOf(snap.running, snap.paused, snap.recording, snap.recordError,
                snap.hasPermission, snap.inCall).joinToString("/")
        val glassKey = key + "/" + (IslandAccessibilityService.instance != null) + "/" +
            IslandState.inCallNow + "/" + (System.currentTimeMillis() - IslandState.officialAt < 90000)
        // 两个 key 分开:玻璃变了不重搭入口格,你正按的格子不被抽走
        if (key != shownKey) { shownKey = key; buildActions(snap) }
        if (glassKey != glassShownKey) { glassShownKey = glassKey; buildGlass(snap) }
        refreshArtwork()   // 签名对账:抓包素材一到,主页当场换
    }

    private fun buildGlass(snap: GuardSnapshot?) {
        val glass = statusGlass ?: return
        glass.removeAllViews()
        val island = IslandAccessibilityService.instance != null
        val recording = snap?.recording == true
        val inCall = IslandState.inCallNow
        // 连接只认证据：官网状态 90 秒内有新值，或通话连着。不亮假点
        val linked = inCall || (IslandState.officialAt > 0 &&
            System.currentTimeMillis() - IslandState.officialAt < 90000)
        val cells = listOf(
            Triple("island", island, if (island) "灵动岛在" else "灵动岛没起来"),
            Triple("record", recording, snap?.line() ?: "还没开始守护"),
            Triple("phone", inCall, if (inCall) "通话中" else "没在通话"),
            Triple("bars", linked, if (linked) "官网连着" else "官网暂时没新状态"))
        for ((i, cell) in cells.withIndex()) {
            val col = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
                contentDescription = cell.third
            }
            val icon = View(this).apply {
                background = LineIcon(cell.first,
                    if (cell.second) 0xFFEBEBF5.toInt() else 0xFF98989F.toInt(),
                    dp(26), 1.7f * resources.displayMetrics.density)
            }
            col.addView(icon, LinearLayout.LayoutParams(dp(26), dp(26)))
            col.addView(label(listOf("灵动岛", "录音", "通话", "官网")[i], AppleTokens.CAPTION1,
                0xFF98989F.toInt()).apply { gravity = Gravity.CENTER },
                LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(4) })
            val dot = View(this).apply {
                background = roundedBg(
                    if (cell.second) IslandColors.YELLOW else 0xFF48484C.toInt(), dp(4).toFloat())
            }
            col.addView(dot, LinearLayout.LayoutParams(dp(7), dp(7)).apply { topMargin = dp(4) })
            glass.addView(col, LinearLayout.LayoutParams(0, -1, 1f))
            if (i < cells.size - 1) glass.addView(View(this).apply {
                setBackgroundColor(0xFF38383A.toInt())
            }, LinearLayout.LayoutParams(1, dp(40)).apply { gravity = Gravity.CENTER_VERTICAL })
        }
    }

    private fun buildActions(snap: GuardSnapshot?) {
        val box = actionBox ?: return
        box.removeAllViews()
        val running = snap?.running == true
        val tiles = ArrayList<View>()
        if (!running) {
            tiles.add(tile("guard", "开始守护，灵动岛常驻；持续录音默认关", dot = false, text = "开始守护") {
                requestPerms()
                KeepAlive.setEnabled(this, true)
                KeepAlive.startGuard(this, ShellService.ACTION_START)
                KeepAlive.scheduleWatchdog(this)
            })
        } else {
            // 录音格自己就是开关，形态就是真实录音状态（第 2 段的源没动）
            val (icon, desc) = when {
                snap.paused -> "record-off" to "持续录音关着（默认关），点这里才打开"
                !snap.hasPermission -> "record-off" to "录音没权限，点这里给录音权限"
                snap.inCall && !snap.recording -> "record-pause" to "通话中录音让了麦，挂断自己恢复；点这里暂停录音"
                snap.recording -> "record-pause" to "持续录音开着，点这里关掉"
                snap.recordError -> "warning" to "录音出错了，日志里有原因；点这里暂停录音"
                else -> "record-pause" to "守护中录音还没起来，点这里暂停录音"
            }
            tiles.add(tile(icon, desc, dot = snap.recording, text = "录音") {
                when {
                    !snap.hasPermission && !snap.paused -> requestPerms()
                    snap.paused -> KeepAlive.startGuard(this, ShellService.ACTION_RESUME)
                    else -> KeepAlive.startGuard(this, ShellService.ACTION_PAUSE)
                }
            })
        }
        tiles.add(tile("log", "运行日志", text = "日志") {
            startActivity(Intent(this, LogViewerActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        })
        tiles.add(tile("globe", "官网胶囊登录", text = "网页登录") {
            startActivity(Intent(this, WebCapsuleActivity::class.java))
        })
        tiles.add(tile("camera", "图案来源," + AvatarSourcePicker.summary(this), text = "图案") {
            AvatarSourcePicker.show(this) { refreshArtwork(); buildHealth() }
        })
        if (running) {
            tiles.add(tile("power", "停止守护", dot = true, text = "停止守护") {
                KeepAlive.setEnabled(this, false)
                KeepAlive.startGuard(this, ShellService.ACTION_STOP)
            })
        }
        gridInto(box, tiles)
    }

    private fun requestPerms() {
        val need = ArrayList<String>()
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) !=
                PackageManager.PERMISSION_GRANTED) {
            need.add(android.Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(
                android.Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED) {
            need.add(android.Manifest.permission.POST_NOTIFICATIONS)
        }
        if (need.isNotEmpty()) requestPermissions(need.toTypedArray(), 1)
    }

    private fun buildHealth() {
        val box = healthBox ?: return
        box.removeAllViews(); healthCurrentRow = null; healthInRow = 0

        // 必选项排第一:图案从哪来。没选过这一行就是黄的,和岛上的提示一个口径
        val kind = AvatarSource.kind(this)
        healthRow("图案来源（必选）", kind != AvatarSourceKind.UNSET &&
            AvatarSource.hint(this) == null, View.OnClickListener {
            AvatarSourcePicker.show(this) { refreshArtwork(); buildHealth() }
        }, statusText = AvatarSourcePicker.summary(this))
        healthRow("助手显示名", true, View.OnClickListener {
            AvatarSourcePicker.showAssistantName(this) { buildHealth() }
        }, statusText = AppConfig.assistantName(this) + " · 在 Muse 里改过名就点这里填")
        val recOn = AppConfig.recordingEnabled(this)
        healthRow("持续录音", true, View.OnClickListener {
            if (recOn) KeepAlive.startGuard(this, ShellService.ACTION_PAUSE)
            else {
                requestPerms()
                KeepAlive.setEnabled(this, true)
                KeepAlive.startGuard(this, ShellService.ACTION_RESUME)
                KeepAlive.scheduleWatchdog(this)
            }
            buildHealth()
        }, statusText = if (recOn)
            "开着 · 分段" + (if (AppConfig.uploadUrl(this).isEmpty())
                "不上传,用完就删" else "传你自己的服务器") + ",点这里关"
        else "关着（默认）· 点这里才打开", unknown = !recOn)
        val autoCall = AppPrefs.autoCall(this)
        healthRow("激活自动通话", true, View.OnClickListener {
            AppPrefs.setAutoCall(this, !autoCall); buildHealth()
        }, statusText = if (autoCall) "开着 · 跳长按页并自动通话,点这里关"
            else "关着（默认）· 跳长按页文字态不自动通话,点这里开", unknown = !autoCall)

        val rec = checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
        healthRow("录音", rec, if (rec) null else View.OnClickListener { requestPerms() })

        val nm = getSystemService(NotificationManager::class.java)
        val notif = nm != null && nm.areNotificationsEnabled()
        healthRow("通知", notif, if (notif) null else View.OnClickListener {
            requestPerms()
            try {
                startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        .putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
            } catch (ignored: Exception) {}
        })

        val battery = KeepAlive.isBatteryWhitelisted(this)
        healthRow("电池白名单", battery, if (battery) null else View.OnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:" + packageName)))
            } catch (e: Exception) {
                try {
                    startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                } catch (ignored: Exception) {}
            }
        })

        val assistant = isDefaultAssistant()
        healthRow("默认数字助理", assistant, if (assistant) null else View.OnClickListener {
            var opened = false
            if (Build.VERSION.SDK_INT >= 29) {
                val rm = getSystemService(RoleManager::class.java)
                if (rm != null && rm.isRoleAvailable(RoleManager.ROLE_ASSISTANT)) {
                    startActivity(rm.createRequestRoleIntent(RoleManager.ROLE_ASSISTANT))
                    opened = true
                }
            }
            if (!opened) {
                try {
                    startActivity(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS))
                } catch (ignored: Exception) {}
            }
        })

        val alarm = KeepAlive.canExactAlarm(this)
        healthRow("精确闹钟", alarm, if (alarm) null else View.OnClickListener {
            if (Build.VERSION.SDK_INT >= 31) {
                try {
                    startActivity(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                            Uri.parse("package:" + packageName)))
                } catch (ignored: Exception) {}
            }
        })

        // 以服务实例存活或系统已开启列表含本服务为准（实测设置已开启但旧检测误报）
        val a11y = IslandAccessibilityService.instance != null ||
                secureSettingContains(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ||
                settingContains(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, "IslandAccessibilityService")
        healthRow("无障碍", a11y, View.OnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            } catch (ignored: Exception) {}
        })

        val nls = secureSettingContains("enabled_notification_listeners") ||
                settingContains("enabled_notification_listeners", "IslandNotificationListener")
        healthRow("通知使用权", nls, View.OnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            } catch (ignored: Exception) {}
        })

        // 网页壳的屏外窗和网页态悬浮窗要这个;岛本身走无障碍 overlay,不靠它
        val overlay = Settings.canDrawOverlays(this)
        healthRow("悬浮窗", overlay, View.OnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:" + packageName)))
            } catch (ignored: Exception) {}
        }, statusText = if (overlay) "已就绪" else "没给,点这里去打开,不然网页壳起不来")

        // 自启动系统不给查:老实说,不许写死已就绪
        healthRow("自启动", true, View.OnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:" + packageName)))
            } catch (ignored: Exception) {}
        }, statusText = "系统不给查,点这里去应用设置看", unknown = true)
    }

    private fun isDefaultAssistant(): Boolean {
        if (Build.VERSION.SDK_INT >= 29) {
            val rm = getSystemService(RoleManager::class.java)
            if (rm != null && rm.isRoleHeld(RoleManager.ROLE_ASSISTANT)) return true
        }
        return secureSettingContains("assistant") ||
                secureSettingContains("voice_interaction_service")
    }

    private fun settingContains(key: String, needle: String): Boolean {
        return try {
            val v = Settings.Secure.getString(contentResolver, key)
            v != null && v.contains(needle)
        } catch (e: Exception) { false }
    }

    private fun secureSettingContains(key: String): Boolean {
        return try {
            val v = Settings.Secure.getString(contentResolver, key)
            v != null && v.contains(packageName)
        } catch (e: Exception) {
            false
        }
    }

    private fun healthRow(labelText: String, ok: Boolean, action: View.OnClickListener?,
                          statusText: String? = null, unknown: Boolean = false) {
        val box = healthBox ?: return
        // 正常设置列表,一行一项,文字是主角(用户:符号格子
        // 一塌糊涂,不知道什么功能是什么功能)。小图标只当辅助,右边
        // 写清已就绪还是要点,能点的带箭头
        val icon = when (labelText) {
            "录音" -> "mic"; "通知" -> "bell"; "电池白名单" -> "battery"
            "默认数字助理" -> "sparkle"; "精确闹钟" -> "clock"
            "无障碍" -> "accessibility"; "通知使用权" -> "bell-eye"
            "悬浮窗" -> "island"; "自启动" -> "power"
            "图案来源（必选）" -> "camera"; "助手显示名" -> "sparkle"
            "持续录音" -> "record"; else -> "gear"
        }
        if (box.childCount > 0) box.addView(View(this).apply {
            setBackgroundColor(0xFF38383A.toInt())
        }, LinearLayout.LayoutParams(-1, 1).apply { leftMargin = dp(52) })
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(11), dp(4), dp(11))
            contentDescription = labelText + if (ok) ",已就绪" else ",没就绪,点这里去设置"
            if (action != null) {
                background = rippleOf(roundedBg(0x00000000, dp(14).toFloat()))
                setOnClickListener(action)
            }
        }
        row.addView(View(this).apply {
            background = roundedBg(0xFF2C2C2E.toInt(), dp(9).toFloat())
            foreground = LineIcon(icon, if (ok && !unknown) IslandColors.YELLOW else 0xFF98989F.toInt(),
                dp(19), 1.6f * resources.displayMetrics.density)
        }, LinearLayout.LayoutParams(dp(34), dp(34)))
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(14), 0, dp(8), 0)
        }
        col.addView(label(labelText, 17f, 0xFFFFFFFF.toInt()))
        col.addView(label(statusText ?: when {
            ok && action != null -> "已就绪,点这里能改"
            ok -> "已就绪"
            action != null -> "没就绪,点这里去系统设置打开"
            else -> "没就绪"
        }, AppleTokens.FOOTNOTE, if (ok || unknown) 0xFF98989F.toInt() else IslandColors.YELLOW).apply {
            setPadding(0, dp(2), 0, 0)
        })
        row.addView(col, LinearLayout.LayoutParams(0, -2, 1f))
        if (action != null) row.addView(View(this).apply {
            background = LineIcon("chevron-left", 0xFF98989F.toInt(), dp(16),
                1.6f * resources.displayMetrics.density)
            rotation = 180f
        }, LinearLayout.LayoutParams(dp(16), dp(16)))
        row.minimumHeight = dp(56)
        box.addView(row, LinearLayout.LayoutParams(-1, -2))
    }

}
