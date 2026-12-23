package com.nailong.shell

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
 * 打开就是奶龙本人（收官段按预览 9 重排）。奶龙占上面三分之一、点它
 * 随机来一个音效；中间一条玻璃是全部状态（岛、录音、通话、连接，
 * 黄点亮着就是在），状态文字只留一句；黄大钮是通话，下面是跟长按页
 * 同一套图标的入口格。控件一个字都没有，权限和一次性设置收进右上
 * 齿轮，不常驻。预览里圈选/看窗口那几格没照搬——那几件事要对着别家
 * 应用的画面做，从主页点进去只能截奶龙自己，我不放假入口。
 */
class MainActivity : Activity() {
    private var status: TextView? = null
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

        // 奶龙本人就是可点的：点一下随机吼啦/干巴呆/爆笑，它弹一下
        val dragon = NailongView(this)
        dragon.contentDescription = "奶龙，点它一下它就出声"
        dragon.isClickable = true
        dragon.setOnClickListener { v ->
            TapSounds.playRandom(this, "主页")
            v.animate().scaleY(0.93f).scaleX(1.04f).setDuration(90)
                .withEndAction {
                    v.animate().scaleY(1f).scaleX(1f).setDuration(380)
                        .setInterpolator(android.view.animation.OvershootInterpolator(2.2f)).start()
                }.start()
        }
        root.addView(dragon, LinearLayout.LayoutParams(dp(200), dp(252)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
        })

        // 状态玻璃：岛/录音/通话/连接，黄点亮着就是在（refresh 现搭）
        val glass = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = roundedBg(0xFF1C1C1E.toInt(), dp(24).toFloat(),
                NailongColors.BORDER_SOFT, 1)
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

        // 黄大钮是通话（预览 9），只有话筒
        val call = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER
            background = rippleOf(roundedBg(NailongColors.YELLOW, dp(999).toFloat()))
            contentDescription = "和奶龙通话"
            addView(View(this@MainActivity).apply {
                background = LineIcon("phone", android.graphics.Color.BLACK, dp(27),
                    1.7f * resources.displayMetrics.density, android.graphics.Color.BLACK)
            }, LinearLayout.LayoutParams(dp(27), dp(27)))
            addView(label("和奶龙通话", 17f, android.graphics.Color.BLACK, bold = true).apply {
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
        // 设置是独立一层(2026-12-21 用户:点齿轮什么都没变,「那个图标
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
                NailongColors.BORDER_SOFT, 1)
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
    }

    /** 齿轮开/关:设置层升起/落下,齿轮变黄/回暗,状态一眼看得出。 */
    private fun setSettingsOpen(open: Boolean) {
        gearOpen = open
        val layer = settingsLayer ?: return
        val sheet = layer.getChildAt(0)
        gearBtn?.let { g ->
            g.background = rippleOf(roundedBg(
                if (open) NailongColors.YELLOW else 0xFF1C1C1E.toInt(),
                dp(999).toFloat(), if (open) 0 else NailongColors.BORDER_SOFT, 1))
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
     *  (2026-12-21 用户)。整格都是触摸区。 */
    private fun tile(icon: String, desc: String, dot: Boolean? = null,
                     dim: Boolean = false, text: String = "", act: (() -> Unit)? = null): View {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            background = rippleOf(roundedBg(0xFF1C1C1E.toInt(), dp(22).toFloat(),
                NailongColors.BORDER_SOFT, 1))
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
                if (dot) NailongColors.YELLOW else 0xFF48484C.toInt(), dp(4).toFloat())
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
        val glassKey = key + "/" + (NailongAccessibilityService.instance != null) + "/" +
            FocusNotif.inCallNow + "/" + (System.currentTimeMillis() - FocusNotif.officialAt < 90000)
        // 两个 key 分开:玻璃变了不重搭入口格,你正按的格子不被抽走
        if (key != shownKey) { shownKey = key; buildActions(snap) }
        if (glassKey != glassShownKey) { glassShownKey = glassKey; buildGlass(snap) }
    }

    private fun buildGlass(snap: GuardSnapshot?) {
        val glass = statusGlass ?: return
        glass.removeAllViews()
        val island = NailongAccessibilityService.instance != null
        val recording = snap?.recording == true
        val inCall = FocusNotif.inCallNow
        // 连接只认证据：官网状态 90 秒内有新值，或通话连着。不亮假点
        val linked = inCall || (FocusNotif.officialAt > 0 &&
            System.currentTimeMillis() - FocusNotif.officialAt < 90000)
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
                    if (cell.second) NailongColors.YELLOW else 0xFF48484C.toInt(), dp(4).toFloat())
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
            tiles.add(tile("guard", "开始守护，录音直传服务器、灵动岛常驻", dot = false, text = "开始守护") {
                requestPerms()
                KeepAlive.setEnabled(this, true)
                KeepAlive.startGuard(this, ShellService.ACTION_START)
                KeepAlive.scheduleWatchdog(this)
            })
        } else {
            // 录音格自己就是开关，形态就是真实录音状态（第 2 段的源没动）
            val (icon, desc) = when {
                snap.paused -> "record" to "录音暂停着，点这里恢复录音"
                !snap.hasPermission -> "record-off" to "录音没权限，点这里给录音权限"
                snap.inCall && !snap.recording -> "record-pause" to "通话中录音让了麦，挂断自己恢复；点这里暂停录音"
                snap.recording -> "record-pause" to "录音守护中，点这里暂停录音"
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
        tiles.add(tile("import", "导入账号包", text = "导入账号") {
            startActivity(Intent(this, AccountImportActivity::class.java))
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

        // 真设置放最上面,权限在下面:对视爆笑是这层里唯一一个用户会
        // 反复来改的东西,埋到九行权限底下等于没有
        autoCallRow() // s118真设置放最上面
        eyeContactRow()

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

        // 以服务实例存活或系统已开启列表含本服务为准（22:57实测设置已开启但旧检测误报）
        val a11y = NailongAccessibilityService.instance != null ||
                secureSettingContains(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ||
                settingContains(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, "NailongAccessibilityService")
        healthRow("无障碍", a11y, View.OnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            } catch (ignored: Exception) {}
        })

        val nls = secureSettingContains("enabled_notification_listeners") ||
                settingContains("enabled_notification_listeners", "NailongNotificationListener")
        healthRow("通知使用权", nls, View.OnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            } catch (ignored: Exception) {}
        })

        var focus: String? = null
        try {
            focus = Settings.Secure.getString(contentResolver, "focus_notifs")
        } catch (ignored: Exception) {}
        val island = focus != null && focus.contains(packageName)
        // 没就绪也给真入口(应用设置),不画点了没反应的行
        healthRow("超级岛白名单", island, View.OnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:" + packageName)))
            } catch (ignored: Exception) {}
        }, statusText = if (island) "已就绪" else "没查到,点这里去应用设置看焦点通知")

        // 自启动系统不给查:老实说,不许写死已就绪(五板斧05纠偏3)
        healthRow("自启动", true, View.OnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:" + packageName)))
            } catch (ignored: Exception) {}
        }, statusText = "系统不给查,点这里去应用设置看", unknown = true)

        aboutSection()
    }

    /** 关于奶龙(2026-12-22 用户:版本号/关于没有,搞一个关于,开源
     *  仓库链接附上要能点开)。苹果 settings.md:不常用信息收进设置区;
     *  lists-and-tables.md:分组列表、行文字简洁、能点的带 disclosure
     *  箭头;layout.md:按重要性排序、相关项分组。版本号真读
     *  PackageInfo,不写死。 */
    private fun aboutSection() {
        val box = healthBox ?: return
        box.addView(label("关于奶龙", 13f, 0xFF98989F.toInt(), bold = true).apply {
            setPadding(dp(4), dp(22), 0, dp(6))
        })
        var verName = "?"; var verCode = 0L; var updated = ""
        try {
            val pi = packageManager.getPackageInfo(packageName, 0)
            verName = pi.versionName ?: "?"
            verCode = if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode
                else @Suppress("DEPRECATION") pi.versionCode.toLong()
            updated = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm",
                java.util.Locale.CHINA).format(java.util.Date(pi.lastUpdateTime))
        } catch (ignored: Exception) {}
        // 头行:图标+名称+版本
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(8), dp(4), dp(8))
            contentDescription = "奶龙,版本 $verName,构建 $verCode"
        }
        head.addView(android.widget.ImageView(this).apply {
            try { setImageDrawable(applicationInfo.loadIcon(packageManager)) }
            catch (ignored: Exception) {}
            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
        }, LinearLayout.LayoutParams(dp(52), dp(52)))
        val hcol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(14), 0, 0, 0)
        }
        hcol.addView(label("奶龙", 20f, 0xFFFFFFFF.toInt(), bold = true))
        hcol.addView(label("版本 $verName（构建 $verCode）", 13f, 0xFF98989F.toInt()).apply {
            setPadding(0, dp(2), 0, 0)
        })
        if (updated.isNotEmpty()) hcol.addView(
            label("安装/更新于 $updated", AppleTokens.FOOTNOTE, 0xFF98989F.toInt()).apply {
                setPadding(0, dp(1), 0, 0)
            })
        head.addView(hcol, LinearLayout.LayoutParams(0, -2, 1f))
        box.addView(head, LinearLayout.LayoutParams(-1, -2))
        box.addView(label("把 Muse 装进手机的系统级助理:长按电源键直接通话," +
            "超级岛实时同步状态,点外面收成岛继续聊。纯原生 Kotlin,自用。",
            13.5f, 0xFF98989F.toInt()).apply {
            setPadding(dp(4), dp(2), dp(4), dp(10)); setLineSpacing(0f, 1.3f)
        })
        aboutLinkRow("开源仓库 Muse_island", "github.com/jinzechen/Muse_island",
            "https://github.com/jinzechen/Muse_island")
        aboutLinkRow("开源仓库 Nailong Password", "github.com/jinzechen/Nailong_Password",
            "https://github.com/jinzechen/Nailong_Password")
        box.addView(View(this).apply { setBackgroundColor(0xFF38383A.toInt()) },
            LinearLayout.LayoutParams(-1, 1).apply { leftMargin = dp(52) })
        box.addView(label("致谢与许可:Muse_island 以 MIT 开源;奶龙形象版权归原权利方," +
            "本应用为自用二创,不对外分发。界面遵循 Apple HIG 设计规范。",
            13f, 0xFF98989F.toInt()).apply {
            setPadding(dp(4), dp(10), dp(4), dp(4)); setLineSpacing(0f, 1.3f)
        })
    }

    private fun aboutLinkRow(title: String, sub: String, url: String) {
        val box = healthBox ?: return
        box.addView(View(this).apply { setBackgroundColor(0xFF38383A.toInt()) },
            LinearLayout.LayoutParams(-1, 1).apply { leftMargin = dp(52) })
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(11), dp(4), dp(11)); minimumHeight = dp(56)
            background = rippleOf(roundedBg(0x00000000, dp(14).toFloat()))
            contentDescription = "$title,点这里在浏览器打开"
            setOnClickListener {
                try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                catch (ignored: Exception) {}
            }
        }
        row.addView(View(this).apply {
            background = roundedBg(0xFF2C2C2E.toInt(), dp(9).toFloat())
            foreground = LineIcon("gear", NailongColors.YELLOW,
                dp(19), 1.6f * resources.displayMetrics.density)
        }, LinearLayout.LayoutParams(dp(34), dp(34)))
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(14), 0, dp(8), 0)
        }
        col.addView(label(title, 17f, 0xFFFFFFFF.toInt()))
        col.addView(label(sub, AppleTokens.FOOTNOTE, 0xFF98989F.toInt()).apply {
            setPadding(0, dp(2), 0, 0); maxLines = 1
        })
        row.addView(col, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(View(this).apply {
            background = LineIcon("chevron-left", 0xFF98989F.toInt(), dp(16),
                1.6f * resources.displayMetrics.density)
            rotation = 180f
        }, LinearLayout.LayoutParams(dp(16), dp(16)))
        box.addView(row, LinearLayout.LayoutParams(-1, -2))
    }

    /** 对视爆笑开关行:样式跟下面九行一模一样(34dp 图标块、17 标题、
     *  12.5 说明、分隔线缩进),右边换成 iOS 尺寸的开关(51×31dp 胶囊
     *  加白圆钮,整行都是触摸区,过 44pt)。颜色守三色令牌:开是奶龙黄,
     *  不借苹果的绿。文字写清它干什么、什么时候不出声,不让人猜。 */
    private fun eyeContactRow() {
        val box = healthBox ?: return
        var on = EyeContactPrefs.enabled(this)
        var thumb = if (on) 1f else 0f   // 0=关 1=开,动画中间值
        val toggle = object : View(this) {
            private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
            override fun onDraw(c: android.graphics.Canvas) {
                val h = height.toFloat(); val w = width.toFloat()
                // 胶囊底:关灰到开黄按 thumb 插值,动效和颜色一拍走完
                fun mix(a: Int, b: Int): Int {
                    fun ch(x: Int, y: Int) = (x + (y - x) * thumb).toInt()
                    return android.graphics.Color.rgb(
                        ch(android.graphics.Color.red(a), android.graphics.Color.red(b)),
                        ch(android.graphics.Color.green(a), android.graphics.Color.green(b)),
                        ch(android.graphics.Color.blue(a), android.graphics.Color.blue(b)))
                }
                paint.color = mix(0xFF48484C.toInt(), NailongColors.YELLOW)
                c.drawRoundRect(android.graphics.RectF(0f, 0f, w, h), h / 2, h / 2, paint)
                val r = h / 2 - dp(2)
                val cx = h / 2 + (w - h) * thumb
                paint.color = 0x33000000   // 圆钮底下一层软影,不画描边
                c.drawCircle(cx, h / 2 + dp(1), r, paint)
                paint.color = 0xFFFFFFFF.toInt()
                c.drawCircle(cx, h / 2, r, paint)
            }
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(11), dp(4), dp(11))
            background = rippleOf(roundedBg(0x00000000, dp(14).toFloat()))
            minimumHeight = dp(56)
        }
        fun describe() {
            row.contentDescription = "对视爆笑," + if (on) "开着,点这里关闭" else "关着,点这里打开"
        }
        describe()
        row.setOnClickListener {
            on = !on
            EyeContactPrefs.setEnabled(this, on)   // 立刻存,通话判定下一拍就读到
            describe()
            android.animation.ValueAnimator.ofFloat(thumb, if (on) 1f else 0f).apply {
                duration = 220
                interpolator = android.view.animation.DecelerateInterpolator(1.4f)
                addUpdateListener { a -> thumb = a.animatedValue as Float; toggle.invalidate() }
                start()
            }
        }
        row.addView(View(this).apply {
            background = roundedBg(0xFF2C2C2E.toInt(), dp(9).toFloat())
            foreground = LineIcon("eye", NailongColors.YELLOW,
                dp(19), 1.6f * resources.displayMetrics.density)
        }, LinearLayout.LayoutParams(dp(34), dp(34)))
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(14), 0, dp(8), 0)
        }
        col.addView(label("对视爆笑", 17f, 0xFFFFFFFF.toInt()))
        col.addView(label("通话时岛上两只奶龙真的看对眼、又正好两边都安静,就小声笑一下;说话时绝不出声",
            13f, 0xFF98989F.toInt()).apply {
            setPadding(0, dp(2), 0, 0); setLineSpacing(0f, 1.25f)
        })
        row.addView(col, LinearLayout.LayoutParams(0, -2, 1f))
        toggle.isClickable = false   // 整行接点击,开关只是样子,免得两层各切一次
        row.addView(toggle, LinearLayout.LayoutParams(dp(51), dp(31)))
        box.addView(row, LinearLayout.LayoutParams(-1, -2))
    }

    private fun autoCallRow() {
        val box = healthBox ?: return
        var on = AppPrefs.autoCall(this)
        var thumb = if (on) 1f else 0f   // 0=关 1=开,动画中间值
        val toggle = object : View(this) {
            private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
            override fun onDraw(c: android.graphics.Canvas) {
                val h = height.toFloat(); val w = width.toFloat()
                // 胶囊底:关灰到开黄按 thumb 插值,动效和颜色一拍走完
                fun mix(a: Int, b: Int): Int {
                    fun ch(x: Int, y: Int) = (x + (y - x) * thumb).toInt()
                    return android.graphics.Color.rgb(
                        ch(android.graphics.Color.red(a), android.graphics.Color.red(b)),
                        ch(android.graphics.Color.green(a), android.graphics.Color.green(b)),
                        ch(android.graphics.Color.blue(a), android.graphics.Color.blue(b)))
                }
                paint.color = mix(0xFF48484C.toInt(), NailongColors.YELLOW)
                c.drawRoundRect(android.graphics.RectF(0f, 0f, w, h), h / 2, h / 2, paint)
                val r = h / 2 - dp(2)
                val cx = h / 2 + (w - h) * thumb
                paint.color = 0x33000000   // 圆钮底下一层软影,不画描边
                c.drawCircle(cx, h / 2 + dp(1), r, paint)
                paint.color = 0xFFFFFFFF.toInt()
                c.drawCircle(cx, h / 2, r, paint)
            }
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(11), dp(4), dp(11))
            background = rippleOf(roundedBg(0x00000000, dp(14).toFloat()))
            minimumHeight = dp(56)
        }
        fun describe() {
            row.contentDescription = "激活自动通话," + if (on) "开着,点这里关闭" else "关着,点这里打开"
        }
        describe()
        row.setOnClickListener {
            on = !on
            AppPrefs.setAutoCall(this, on)   // 立刻存,通话判定下一拍就读到
            describe()
            android.animation.ValueAnimator.ofFloat(thumb, if (on) 1f else 0f).apply {
                duration = 220
                interpolator = android.view.animation.DecelerateInterpolator(1.4f)
                addUpdateListener { a -> thumb = a.animatedValue as Float; toggle.invalidate() }
                start()
            }
        }
        row.addView(View(this).apply {
            background = roundedBg(0xFF2C2C2E.toInt(), dp(9).toFloat())
            foreground = LineIcon("phone", NailongColors.YELLOW,
                dp(19), 1.6f * resources.displayMetrics.density)
        }, LinearLayout.LayoutParams(dp(34), dp(34)))
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(14), 0, dp(8), 0)
        }
        col.addView(label("激活自动通话", 17f, 0xFFFFFFFF.toInt()))
        col.addView(label("开:长按/点岛中间跳长按页并自动通话;关(默认):同样跳长按页,文字态不自动通话,手动点通话才拨",
            AppleTokens.FOOTNOTE, 0xFF98989F.toInt()).apply {
            setPadding(0, dp(2), 0, 0); setLineSpacing(0f, 1.25f)
        })
        row.addView(col, LinearLayout.LayoutParams(0, -2, 1f))
        toggle.isClickable = false   // 整行接点击,开关只是样子,免得两层各切一次
        row.addView(toggle, LinearLayout.LayoutParams(dp(51), dp(31)))
        box.addView(row, LinearLayout.LayoutParams(-1, -2))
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
        // 正常设置列表,一行一项,文字是主角(2026-12-21 用户:符号格子
        // 一塌糊涂,不知道什么功能是什么功能)。小图标只当辅助,右边
        // 写清已就绪还是要点,能点的带箭头
        val icon = when (labelText) {
            "录音" -> "mic"; "通知" -> "bell"; "电池白名单" -> "battery"
            "默认数字助理" -> "sparkle"; "精确闹钟" -> "clock"
            "无障碍" -> "accessibility"; "通知使用权" -> "bell-eye"
            "超级岛白名单" -> "island"; "自启动" -> "power"; else -> "gear"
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
            foreground = LineIcon(icon, if (ok && !unknown) NailongColors.YELLOW else 0xFF98989F.toInt(),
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
        }, AppleTokens.FOOTNOTE, if (ok || unknown) 0xFF98989F.toInt() else NailongColors.YELLOW).apply {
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
