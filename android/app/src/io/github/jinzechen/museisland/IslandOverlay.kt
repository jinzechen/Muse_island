package io.github.jinzechen.museisland

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 唯一显示的岛（用户定：只留下面那个圆形效果、放大，
 * 去掉上面系统超级岛的重复显示）。自绘 overlay 胶囊：大圆头像 76dp +
 * 官网状态文字原样。焦点通知不再上岛（IslandState 只存状态/帧）。
 * HIG：胶囊高 88dp、头像圆 76dp、文字 17sp、圆角同心、半透明深色+细描边。
 */
class IslandOverlay(private val svc: AccessibilityService) {
    private val main = Handler(Looper.getMainLooper())
    private var wm: WindowManager? = null
    private var pill: LinearLayout? = null
    private var avatar: IslandAvatarView? = null
    private var callAvatar: IslandAvatarView? = null
    private var lastCoexistLog = ""
    private var label: TextView? = null
    private var spacer: View? = null
    private var taskPanel: TextView? = null
    private var topRowView: LinearLayout? = null
    private var callRight = false
    private var expanded = false
    private var shown = false
    private var winParams: WindowManager.LayoutParams? = null
    private var cutCxStored = 0
    private var cutLeftStored = 0
    private var cutRightStored = 0
    private var sbHStored = 0
    private var geomStored: IslandGeometryPolicy.Geom? = null
    // 触摸窗与显示窗分开(用户:岛站着,搜索框点不开)。
    // 岛高约245px、状态栏152px,垂进内容区约93px 正压搜索框中间,而窗口
    // 就等于胶囊矩形、安卓不给单窗设触摸子区,所以显示窗整窗穿透,
    // 只在状态栏高度内留一条透明触摸带接单击/长按。布局外观一像素不动。
    private var touchView: View? = null
    private var touchParams: WindowManager.LayoutParams? = null
    // 分区（用户定的 A）：形象带点助手放音效，文字有自己一小块
    // 触摸窗贴着文字真实位置（点中间文字开对话页对话）。岛冻结布局
    // 一像素不动，加的只有触摸。代价说清：文字那一小条（最宽 150dp、
    // 文字多高它多高）底下的应用点不到，这是「文字要能点」的直接结果；
    // 搜索框其余部分照样能点，真机验收专门看这一条。
    private var textTouchView: View? = null
    private var textTouchParams: WindowManager.LayoutParams? = null
    private var tempHiddenNow = false
    private var lockHiddenNow = false // s115锁屏维度,几何冻结只动显示/触摸权
    private var downRawX = 0f
    private var downRawY = 0f
    // 岛字幕(用户授权的唯一展开:说话/汇报时岛往下来显示真文字)。
    // 字幕在显示窗里,整窗穿透,触摸带不跟宽度;形象行和状态文字锁回原始内宽居中,
    // 屏幕位置跟常态一致,收回完全还原。翻卡/收回一次性预约(Capsulyric节奏)。
    private var captionView: TextView? = null
    private var hintView: TextView? = null   // 没选图案/素材没到时的引导行
    private var captionOn = false
    private var widthAnim: android.animation.ValueAnimator? = null
    // s267胶囊形:背景drawable+当前半径,展开/收回半径过渡不跳变
    private var pillBg: GradientDrawable? = null
    private var curRadius = 0f
    private var radiusAnim: android.animation.ValueAnimator? = null
    private fun reduceMotion(): Boolean = try {
        android.provider.Settings.Global.getFloat(svc.contentResolver,
            android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
    } catch (e: Exception) { false }
    /** 半径过渡到目标(常态胶囊高/2四边R角,展开24dp),减动效直达。 */
    private fun animateRadius(target: Float) {
        val bg = pillBg ?: return
        if (curRadius == target) return
        radiusAnim?.cancel()
        if (reduceMotion() || curRadius == 0f) { curRadius = target; bg.cornerRadius = target; return }
        val from = curRadius
        radiusAnim = android.animation.ValueAnimator.ofFloat(from, target).apply {
            duration = 300
            interpolator = android.view.animation.PathInterpolator(0.22f, 1f, 0.36f, 1f)
            addUpdateListener { curRadius = it.animatedValue as Float; bg.cornerRadius = curRadius }
            start()
        }
    }
    private val captionTick = Runnable { update() }
    private val statusExpiryTick = Runnable { update() }   // 90 秒到点回常态，不等下一次推送
    // s129/s130去抖:姿态稳定600ms才切、状态文字800ms、同文不重绘;
    // 右形象通话期(含拨号意图)常驻,撤下须稳定600ms。几何一像素不动。
    private val clipGate = StableGate<AvatarClip>(600)
    private val textGate = StableGate<String>(800)
    private val rightGate = RightAvatarGate(600)
    private val widthGate = StableGate<Int>(600) // s132形态(150/240/320)迟滞
    private val debounceTick = Runnable { update() }
    private fun scheduleDebounceCheck() {
        val now = System.currentTimeMillis()
        val d = listOf(clipGate.pendingDelayMs(now), textGate.pendingDelayMs(now),
            rightGate.pendingDelayMs(now), widthGate.pendingDelayMs(now))
            .filter { it >= 0 }.minOrNull()
        main.removeCallbacks(debounceTick)
        if (d != null) main.postDelayed(debounceTick, d + 30)
    }
    // 字幕一层闸门（集成）：岛布局一像素不动，只压显示权。
    // 页面在场只留常态 150dp；临时隐身整颗 INVISIBLE 且触摸带不吃触摸
    /** s115统一组合判定:tempHidden||landscape||lockHidden任一成立,
     *  三窗INVISIBLE+触摸窗NOT_TOUCHABLE;全清才VISIBLE。所有恢复路径走这里。 */
    private fun applyVisibility() {
        val hidden = tempHiddenNow || landscapeHidden || lockHiddenNow
        val vis = if (hidden) View.INVISIBLE else View.VISIBLE
        pill?.visibility = vis
        textTouchView?.visibility = vis
        touchView?.visibility = vis
        touchView?.let { tv -> touchParams?.let { tp ->
            tp.flags = if (hidden) tp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                else tp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            try { wm?.updateViewLayout(tv, tp) } catch (ignored: Exception) {}
        } }
        textTouchView?.let { tv -> textTouchParams?.let { tp ->
            tp.flags = if (hidden) tp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                else tp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            try { wm?.updateViewLayout(tv, tp) } catch (ignored: Exception) {}
        } }
    }
    /** update兜底:亮屏时与真实锁屏状态对账,广播漏收/常亮上锁也能纠正。 */
    private fun syncLockFromKeyguard() {
        val interactive = try { (svc.getSystemService(Context.POWER_SERVICE)
            as android.os.PowerManager).isInteractive } catch (e: Exception) { true }
        if (!interactive) { // s137息屏即撤,广播漏收也兜底
            if (!IslandGate.lockHidden) IslandGate.setLockHidden(true, "息屏兜底")
            return
        }
        val showing = LockGate.isKeyguardShowing(svc)
        if (showing != IslandGate.lockHidden) {
            RunLog.i("锁屏", "兜底纠正 lockHidden=" + showing + " keyguard=" + showing)
            IslandGate.setLockHidden(showing, "update兜底")
        }
    }
    private val gateImpl = object : IslandGate.Impl {
        override fun onTempHidden(hidden: Boolean, why: String) {
            main.post {
                tempHiddenNow = hidden
                if (hidden) widthAnim?.cancel()
                applyVisibility()
                if (!hidden) update()
            }
        }
        override fun onPagePresent(present: Boolean, why: String) {
            main.post { if (present) expanded = false; update() }
        }
        override fun onLockHidden(hidden: Boolean, why: String) {
            main.post {
                lockHiddenNow = hidden
                if (hidden) { widthAnim?.cancel(); expanded = false }
                applyVisibility()
                RunLog.i("锁屏", (if (hidden) "撤岛" else "恢复岛") + "(" + why + ") 通话不断、岛" +
                    (if (hidden) "不显示" else "回来"))
                if (!hidden) update()
            }
        }
        override fun islandAttached(): Boolean {
            val pv = pill ?: return false
            return shown && pv.isAttachedToWindow && pv.windowToken != null &&
                pv.width > 0 && pv.height > 0
        }
        override fun windowState(): String {
            val pv = pill ?: return "岛对象在、窗还没建"
            return "shown=" + shown + " attached=" + pv.isAttachedToWindow +
                " token=" + (pv.windowToken != null) + " " + pv.width + "x" + pv.height +
                " 可见=" + pv.visibility + " 隐身=" + tempHiddenNow +
                " 右形象=" + (callAvatar?.visibility == View.VISIBLE)
        }
        override fun reshow(why: String) {
            RunLog.i("系统", "重挂岛窗(" + why + ") | 之前=" + windowState())
            show()
        }
    }

    // 横屏岛隐身、回竖屏复位居中（上游 v35：退出横屏岛曾卡左边缘没回
    // 挖孔边）。竖屏冻结布局一像素不动，只压显示权；横屏不挡视频。
    // 苹果 HIG live-activities.md › Support limited width presentations：
    // 横屏岛空间受限时收起呈现；layout.md › Adaptability：旋转后
    // 体验保持熟悉、尊重安全区。
    private var landscapeHidden = false
    private val orientTick = object : Runnable {
        override fun run() { syncLockFromKeyguard(); applyOrientation()
            main.postDelayed(this, 800) } // s137锁屏对账800ms一轮,解锁1s内恢复
    }
    private fun applyOrientation() {
        if (!shown || pill == null) return
        val dm = svc.resources.displayMetrics
        val landscape = dm.widthPixels > dm.heightPixels
        if (landscape == landscapeHidden) return
        landscapeHidden = landscape
        if (landscape) {
            widthAnim?.cancel()
            applyVisibility()
            RunLog.i("岛", "横屏岛隐身 | 屏=" + dm.widthPixels + "x" + dm.heightPixels)
        } else {
            // 回竖屏：重算挖孔中心复位，不许卡左边缘
            var cutCx = dm.widthPixels / 2
            try {
                if (android.os.Build.VERSION.SDK_INT >= 30) {
                    val r = wm?.currentWindowMetrics?.windowInsets?.displayCutout?.boundingRectTop
                    if (r != null && r.width() > 0) cutCx = r.centerX()
                }
            } catch (ignored: Exception) {}
            cutCxStored = cutCx
            val x = geomStored?.x ?: (cutCx - dp(49))
            winParams?.let { wp ->
                wp.x = x; wp.y = geomStored?.topInset ?: 0
                pill?.let { try { wm?.updateViewLayout(it, wp) } catch (ignored: Exception) {} }
            }
            touchParams?.let { tp ->
                tp.x = x; tp.y = 0
                if (!tempHiddenNow && !lockHiddenNow)
                    tp.flags = tp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
                touchView?.let { try { wm?.updateViewLayout(it, tp) } catch (ignored: Exception) {} }
            }
            applyVisibility() // s115组合判定,锁屏里转回竖屏不复活
            RunLog.i("岛", "回竖屏岛复位居中 | 挖孔中心=" + cutCx + " x=" + x)
            update()
        }
    }

    init { main.postDelayed(orientTick, 800) }

    private fun dp(v: Int): Int =
        (v * svc.resources.displayMetrics.density).toInt()

    fun show() {
        main.post {
            expanded = false // s132重挂不残留展开态
            if (LockGate.isKeyguardShowing(svc))
                IslandGate.setLockHidden(true, "show对账") // s137锁屏重挂也先撤
            if (shown && gateImpl.islandAttached()) { update(); return@post }
            if (shown) { // s136布尔说有实物没了:拆干净重挂三窗
                RunLog.w("系统", "岛的布尔说在、窗口实物不在，我拆了重挂 | " + gateImpl.windowState())
                listOf(pill, touchView, textTouchView).forEach { v ->
                    if (v != null) try { wm?.removeView(v) } catch (ignored: Exception) {}
                }
                shown = false; pill = null; touchView = null; textTouchView = null
            }
            try {
                val ctx: Context = svc
                val pillView = LinearLayout(ctx)
                pill = pillView
                pillView.orientation = LinearLayout.VERTICAL // 图案上、文字下方红线处
                pillView.gravity = Gravity.CENTER_HORIZONTAL
                // s267椭圆胶囊:四边R角(半径=胶囊高/2),黑不透明+顶部受光微渐变
                // +0.5dp keyline(液态玻璃边缘受光克制版,live-activities黑底+keyline)
                // HIG live-activities Compact:内容分居摄像头两侧贴紧、不遮状态栏关键信息
                val sbId0 = svc.resources.getIdentifier("status_bar_height", "dimen", "android")
                val sbH0 = if (sbId0 > 0) svc.resources.getDimensionPixelSize(sbId0) else dp(47)
                sbHStored = sbH0
                val capH0 = IslandGeometryPolicy.capsuleHeight(sbH0, svc.resources.displayMetrics.density)
                val bg = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                    intArrayOf(0xFF1C1C1F.toInt(), 0xFF000000.toInt()))
                curRadius = capH0 / 2f
                bg.cornerRadius = curRadius // 四角同半径,不是上平下圆的梯形
                bg.setStroke(maxOf(1, (0.5f * svc.resources.displayMetrics.density).toInt()),
                    0x33FFFFFF)
                pillBg = bg
                pillView.background = bg
                pillView.setPadding(0, 0, 0, 0)
                pillView.clipChildren = true; pillView.clipToPadding = true // 形象不许画出边框
                pillView.elevation = 0f
                val avatarView = IslandAvatarView(ctx) // 本地原素材硬解循环,圆裁在视图里
                avatar = avatarView
                avatarView.contentDescription = "灵动岛图案"
                val topRow = LinearLayout(ctx); topRowView = topRow; topRow.orientation = LinearLayout.HORIZONTAL
                topRow.gravity = Gravity.CENTER_VERTICAL
                val avatarPx = IslandGeometryPolicy.avatarSize(sbH0, svc.resources.displayMetrics.density)
                // 同心边距:左距=(胶囊高-形象)/2,与上下距相等(live-activities同心放置)
                topRow.setPadding(((capH0 - avatarPx) / 2).coerceAtLeast(dp(4)), 0, dp(4), 0)
                topRow.clipChildren = true; topRow.clipToPadding = true
                topRow.addView(avatarView, LinearLayout.LayoutParams(avatarPx, avatarPx).apply { gravity = Gravity.CENTER_VERTICAL }) // 左形象完全在状态栏内
                val spacerView = View(ctx); spacer = spacerView
                topRow.addView(spacerView, LinearLayout.LayoutParams(dp(26), dp(1))) // spacer正对挖孔,宽由算法定
                // 右:实时对话形象,与左同存在(用户定);非通话隐藏,左图/文字排版不动
                val callView = IslandAvatarView(ctx); callAvatar = callView
                callView.contentDescription = "通话图案"
                callView.setVoiceGated(true)   // 口型第一档：下行出声才动，布局不动
                callView.visibility = View.GONE
                topRow.addView(callView, LinearLayout.LayoutParams(avatarPx, avatarPx).apply { gravity = Gravity.CENTER_VERTICAL })
                pillView.addView(topRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, capH0)) // s267行高=胶囊高
                val labelView = TextView(ctx)
                label = labelView
                labelView.setTextColor(0xFFF5F5F7.toInt())
                labelView.textSize = 12.5f
                labelView.typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
                labelView.letterSpacing = 0.01f
                labelView.includeFontPadding = false // 光学居中,不贴上/下沿
                labelView.maxLines = 1
                labelView.ellipsize = android.text.TextUtils.TruncateAt.END
                labelView.gravity = Gravity.CENTER_VERTICAL or Gravity.START
                // 字与形象同行:挖孔右侧、右形象左侧,垂直居中不贴下沿
                topRow.addView(labelView, 2, LinearLayout.LayoutParams(dp(40), LinearLayout.LayoutParams.MATCH_PARENT))
                val hint = TextView(ctx); hintView = hint
                hint.setTextColor(0xFFFFD60A.toInt()); hint.textSize = 11.5f
                hint.maxLines = 1; hint.gravity = Gravity.CENTER
                hint.ellipsize = android.text.TextUtils.TruncateAt.END
                hint.visibility = View.GONE
                hint.setPadding(dp(6), dp(1), dp(6), dp(4))
                pillView.addView(hint, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT))
                val panel = TextView(ctx); taskPanel = panel
                panel.setTextColor(0xFFFFFFFF.toInt()); panel.textSize = 13f; panel.gravity = Gravity.CENTER
                panel.visibility = View.GONE; panel.setPadding(dp(8),dp(6),dp(8),dp(8))
                pillView.addView(panel, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
                val cap = TextView(ctx); captionView = cap
                cap.setTextColor(0xFFFFFFFF.toInt()); cap.textSize = 17f // HIG正文17
                cap.setLineSpacing(0f, 1.3f); cap.maxLines = 4
                cap.gravity = Gravity.START; cap.visibility = View.GONE
                cap.setPadding(dp(14), dp(8), dp(14), dp(12))
                pillView.addView(cap, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
                avatarView.isClickable=false; labelView.isClickable=false
                // 单击开面板/长按唤醒挪到状态栏触摸带上(见下),胶囊本身不吃触摸
                val windowManager =
                    ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                wm = windowManager
                val islandW = dp(132) // 初值,update按算法定宽
                val p = WindowManager.LayoutParams(
                    islandW, capH0, // s267窗高=胶囊高,上下各留4dp全在状态栏内
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE // 显示窗穿透,不挡搜索框
                            or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                            or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                            or WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED, // TextureView要硬件加速窗
                    PixelFormat.TRANSLUCENT
                )
                p.gravity = Gravity.TOP or Gravity.START
                var cutCx = svc.resources.displayMetrics.widthPixels/2; var cutW = dp(22)
                var cutL = cutCx - cutW/2; var cutR = cutCx + cutW/2
                try { if (android.os.Build.VERSION.SDK_INT>=30) {
                    val cut = windowManager.currentWindowMetrics.windowInsets.displayCutout
                    val r = cut?.boundingRectTop
                    if (r!=null && r.width()>0) { cutCx=r.centerX(); cutW=r.width(); cutL=r.left; cutR=r.right; Log.i(TAG,"DisplayCutout rect="+r) }
                }} catch(e:Exception){ Log.w(TAG,"cutout",e) }
                cutLeftStored = cutL; cutRightStored = cutR
                val geom0 = IslandGeometryPolicy.compute(svc.resources.displayMetrics.widthPixels,
                    sbHStored, cutL, cutR, svc.resources.displayMetrics.density, dp(28), false, 0)
                geomStored = geom0
                p.x = geom0.x; p.width = geom0.width
                spacer?.layoutParams = LinearLayout.LayoutParams(geom0.spacerWidth, dp(1))
                label?.layoutParams = LinearLayout.LayoutParams(geom0.labelWidth, LinearLayout.LayoutParams.MATCH_PARENT)
                Log.i(TAG, "island geom x=" + geom0.x + " w=" + geom0.width + " h=" + geom0.height + " cut=" + cutL + "-" + cutR)
                if (android.os.Build.VERSION.SDK_INT >= 30)
                    p.layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                val sbH = sbHStored
                p.y = geom0.topInset // s267胶囊上留白4dp,底边距状态栏下沿4dp
                winParams = p; cutCxStored = cutCx
                windowManager.addView(pillView, p)
                // 透明触摸带:宽同岛、高=状态栏高,底边正好停在内容区上沿。
                // 形象(19~175px)大半在带内,点形象/点岛上半截照旧开面板、长按唤醒;
                // 文字和面板那截触摸直接落到下面应用,搜索框整条能点。
                val tv = View(ctx); touchView = tv
                tv.isClickable = true; tv.isLongClickable = true
                tv.contentDescription = "灵动岛：点这里对话，长按唤醒"
                tv.setOnTouchListener { _, e ->
                    when (e.actionMasked) {
                        android.view.MotionEvent.ACTION_DOWN -> {
                            downRawX = e.rawX; downRawY = e.rawY
                            // s267按压反馈:胶囊轻缩0.97,苹果式触感(motion简短精确)
                            if (!reduceMotion()) pill?.animate()?.scaleX(0.97f)?.scaleY(0.97f)
                                ?.setDuration(120)?.start()
                        }
                        android.view.MotionEvent.ACTION_UP,
                        android.view.MotionEvent.ACTION_CANCEL ->
                            pill?.animate()?.scaleX(1f)?.scaleY(1f)?.setDuration(260)
                                ?.setInterpolator(android.view.animation.PathInterpolator(0.22f, 1f, 0.36f, 1f))?.start()
                    }
                    false   // 只记落点，点击/长按照常走
                }
                tv.setOnClickListener {
                    if (LockGate.blocked(ctx, "岛点开")) return@setOnClickListener
                    // 分区按形象在屏幕上的真实位置判：面板展开岛变宽、形象
                    // 跟着挪，固定 dp 分区会错位。右槽没通话是空的，不装有龙
                    val zone = IslandTouchPolicy.zone(downRawX, downRawY,
                        rectOnScreen(avatar),
                        if (callAvatar?.visibility == View.VISIBLE) rectOnScreen(callAvatar) else null,
                        dp(6))
                    when (zone) {
                        IslandTouchPolicy.Zone.ARTWORK_LEFT,
                        IslandTouchPolicy.Zone.ARTWORK_RIGHT ->
                            // 图案还没着落时,点图案就是去选图案;着落了点哪儿都办事
                            if (AvatarSource.hint(ctx) != null) openApp(ctx)
                            else islandMainAction(ctx)
                        IslandTouchPolicy.Zone.OTHER -> islandMainAction(ctx)
                    }
                }
                tv.setOnLongClickListener { wakeFromIsland(ctx); true }
                val tp = WindowManager.LayoutParams(
                    islandW, sbH,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                            or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT
                )
                tp.gravity = Gravity.TOP or Gravity.START
                tp.x = p.x; tp.y = 0; tp.width = p.width
                if (android.os.Build.VERSION.SDK_INT >= 30)
                    tp.layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                touchParams = tp
                windowManager.addView(tv, tp)
                Log.i(TAG, "touch strip w=" + islandW + " h=" + sbH + " (status bar only)")
                // 文字触摸窗：先给个名义位置，update 里按文字真实 bounds 对齐
                val ttv = View(ctx); textTouchView = ttv
                ttv.isClickable = true; ttv.isLongClickable = true
                ttv.contentDescription = "岛上状态文字，点这里开对话页对话"
                ttv.setOnClickListener { islandMainAction(ctx) }
                ttv.setOnLongClickListener { wakeFromIsland(ctx); true }
                val ttp = WindowManager.LayoutParams(
                    islandW, dp(22),
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                            or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT
                )
                ttp.gravity = Gravity.TOP or Gravity.START
                ttp.x = cutCx; ttp.y = 0
                if (android.os.Build.VERSION.SDK_INT >= 30)
                    ttp.layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                textTouchParams = ttp
                windowManager.addView(ttv, ttp)
                shown = true
                lockHiddenNow = IslandGate.lockHidden; applyVisibility()
                IslandGate.register(gateImpl)
                // 不自加缩放动画（跳动源），只播官网动画drawable
                update()
                Log.i(TAG, "island fused in status bar sbH=" + sbHStored + " avatarPx=" + IslandGeometryPolicy.avatarSize(sbHStored, svc.resources.displayMetrics.density))
            } catch (e: Exception) {
                Log.e(TAG, "overlay show failed", e)
            }
        }
    }

    private fun rectOnScreen(v: View?): IntArray? {
        if (v == null || v.width <= 0 || v.height <= 0) return null
        val loc = IntArray(2); v.getLocationOnScreen(loc)
        return intArrayOf(loc[0], loc[1], loc[0] + v.width, loc[1] + v.height)
    }

    /** s117:点两形象间空白/中间文字跳对话页对话。覆盖旧定版
     *  「点中间开对话页对话面板」——以新反馈为准,任务面板不再由岛中间打开。
     *  分区不变:两形象真实rect+容差优先放音效,中间才进这里,不误触。 */
    private fun islandMainAction(ctx: Context) {
        if (LockGate.blocked(ctx, "岛中间/文字")) return
        expanded = false
        RunLog.i("按钮", "你点了岛中间/文字,跳对话页对话(s117,不再开最近任务面板)")
        WakeRouter.wake(ctx, "岛中间/文字")
        update()
    }

    private fun wakeFromIsland(ctx: Context) {
        if (LockGate.blocked(ctx, "岛长按")) return
        Log.i(TAG, "island longclick wake call")
        val i = Intent(ctx, ShellService::class.java).setAction(ShellService.ACTION_WAKE)
        try { ctx.startForegroundService(i) } catch (e: Exception) { ctx.startService(i) }
    }

    /** 文字触摸窗贴到文字真实位置。宽封顶 150dp 居中，字幕/面板变宽时
     *  不跟着把底下应用整条挡住；高就是文字自己的高。 */
    private fun alignTextTouch() {
        val ttv = textTouchView ?: return
        val ttp = textTouchParams ?: return
        val lv = label ?: return
        if (tempHiddenNow || landscapeHidden || lockHiddenNow || !shown) { ttv.visibility = View.INVISIBLE; return }
        if (lv.width <= 0 || lv.height <= 0) return
        val loc = IntArray(2); lv.getLocationOnScreen(loc)
        val w = minOf(dp(150), lv.width + dp(16))
        val x = loc[0] + lv.width / 2 - w / 2
        if (ttp.width != w || ttp.height != lv.height || ttp.x != x || ttp.y != loc[1]) {
            ttp.width = w; ttp.height = lv.height; ttp.x = x; ttp.y = loc[1]
            try { wm?.updateViewLayout(ttv, ttp) } catch (ignored: Exception) {}
        }
        if (ttv.visibility != View.VISIBLE) ttv.visibility = View.VISIBLE
    }

    fun update() {
        main.post {
            syncLockFromKeyguard() // s115兜底,锁着三窗保持撤下
            if (!shown || pill == null) return@post
            lockHiddenNow = IslandGate.lockHidden || LockGate.isKeyguardShowing(svc)
            if (lockHiddenNow) { expanded = false; applyVisibility() } // s137三窗INVISIBLE+NOT_TOUCHABLE
            // 同存在:左=状态素材(官方状态词只驱动切换),右=通话全身素材。
            // 都是本地原文件硬解循环;死页/空状态停在最后真素材,不跳兜底图。
            val avatarView = avatar
            // 单一 Phase 状态源:岛和长按页读同一份快照。statusText 仍是
            // 官网原样文字,岛的布局/选素材逻辑一个像素、一条规则都没动。
            val snap = IslandPhase.snapshot()
            val stateText = snap.statusText
            // 状态过期/空闲时形象也回常态。页面冻住时头像 sha 跟状态词一起
            // 冻，只修文字的话岛上还是那副干旧活儿的样子。布局一像素没动
            val statusFresh = OfficialStatusPolicy.isFresh(IslandState.officialText,
                IslandState.officialAt, System.currentTimeMillis(), snap.inCall)
            val byPageRaw = if (statusFresh) AvatarAssets.clipBySha(svc, IslandState.pageAvSha) else null
            val byWord = AvatarAssets.clipOf(stateText)
            // 交叉校验:忙碌词在场,页面 sha 却说站立/通话全身,说明选中的
            // 是叠着的幽灵视频,不认它,按状态词播(:官网抱电脑干活,
            // 岛左站着发呆)。页面 sha 跟状态词不打架时仍以页面身份为准
            val byPage = if ((byPageRaw == AvatarClip.IDLE || byPageRaw == AvatarClip.CALL) &&
                    byWord != null && byWord != AvatarClip.IDLE) null else byPageRaw
            val wantClip = when {
                !statusFresh && !snap.inCall -> AvatarClip.IDLE
                byPage != null -> byPage
                else -> byWord ?: AvatarClip.IDLE
            }
            val shownClip = clipGate.offer(wantClip, System.currentTimeMillis())
            avatarView?.setClip(shownClip,
                if (shownClip == wantClip && byPage != null) IslandState.pageAvPhaseMs else 0)
            // 忙碌词还新鲜就预约到点复查：90 秒没新值，岛自己回常态，
            // 不指望页面再推一次（那次推送正是可能永远不来的东西）
            main.removeCallbacks(statusExpiryTick)
            if (!snap.inCall && IslandState.officialAt > 0 &&
                    !OfficialStatusPolicy.isIdle(IslandState.officialText)) {
                val left = IslandState.officialAt + OfficialStatusPolicy.STALE_MS + 200 -
                    System.currentTimeMillis()
                if (left > 0) main.postDelayed(statusExpiryTick, left)
            }
            if (sbHStored > 0 && IslandGate.islandHeightPx != sbHStored) {
                IslandGate.islandHeightPx = sbHStored // 常态高=状态栏,网页不再被岛压
                try { WebCapsule.get(svc).refreshTopInset() } catch (e: Exception) {}
            }
            val screenOn = try { (svc.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager).isInteractive } catch (e: Exception) { true }
            avatarView?.setActive(screenOn)
            val callView = callAvatar
            // s150右形象非通话不显示:通话/拨号意图才出现(立即),
            // 非通话稳定600ms撤下防闪;岛几何通话时一像素不动
            val showCall = rightGate.offer(snap.inCall || IslandPhase.callIntent,
                System.currentTimeMillis())
            if (callView != null) {
                if (showCall) {
                    callView.setClip(AvatarClip.CALL)
                    if (callView.visibility != View.VISIBLE) {
                        callView.visibility = View.VISIBLE
                        if (!reduceMotion()) { // s267右形象缩放淡入,不硬跳
                            callView.alpha = 0f; callView.scaleX = 0.8f; callView.scaleY = 0.8f
                            callView.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(220)
                                .setInterpolator(android.view.animation.PathInterpolator(0.22f, 1f, 0.36f, 1f)).start()
                        }
                    }
                } else if (callView.visibility != View.GONE) callView.visibility = View.GONE
                callView.setActive(screenOn && showCall)
            }
            val coexist = "inCall=" + IslandState.inCallNow + " left=" + AvatarAssets.clipOf(stateText) +
                " pageClip=" + byPage + "/" + byPageRaw + " sha=" + IslandState.pageAvSha.take(8) + " right=" + showCall
            if (coexist != lastCoexistLog) { lastCoexistLog = coexist; Log.i(TAG, "coexist " + coexist) }
            val t = textGate.offer(snap.statusText, System.currentTimeMillis())
            // 官网状态过过期规矩后的那一句，旧值到点退回「助手」;s130文字800ms去抖
            val labelView = label
            if (labelView != null && t != labelView.text.toString()) {
                labelView.text = t
                if (!reduceMotion()) { // s267状态字淡入上移,不硬切
                    labelView.alpha = 0.35f; labelView.translationY = dp(2).toFloat()
                    labelView.animate().alpha(1f).translationY(0f).setDuration(180)
                        .setInterpolator(android.view.animation.PathInterpolator(0.22f, 1f, 0.36f, 1f)).start()
                }
            }
            // 图案引导:没选/没抓到/没选图时默认图形下面挂一句,齐了就消失
            val hint = AvatarSource.hint(svc)
            hintView?.let { hv ->
                if (hint == null) { if (hv.visibility != View.GONE) hv.visibility = View.GONE }
                else {
                    if (hv.text.toString() != hint) hv.text = hint
                    if (hv.visibility != View.VISIBLE) hv.visibility = View.VISIBLE
                }
            }
            val mayExpand = IslandGate.islandMayExpand   // !tempHidden && !pagePresent
            val panel = taskPanel
            if (panel != null) {
                panel.visibility = if (expanded && mayExpand) View.VISIBLE else View.GONE
                if (expanded && mayExpand) { val tt = taskText(); if (panel.text.toString() != tt) panel.text = tt }
            }
            // 字幕卡:到点翻卡,最后一张读完+linger且没在出声才收(话说一半不收)
            val nowC = System.currentTimeMillis()
            var capFrame: CaptionPager.Frame? = null
            synchronized(IslandState.captionPager) {
                if (IslandState.captionPager.hasText()) {
                    val f = IslandState.captionPager.display(nowC)
                    val expireAt = maxOf(IslandState.captionPager.lastCardReadAtMs(),
                        IslandState.captionAt + 3500L)
                    if (f.isLastCard && nowC >= expireAt && nowC - IslandState.captionSpeakingAt > 2000L) {
                        IslandState.captionPager.clear()
                    } else capFrame = f
                }
            }
            val wantCaption = mayExpand && capFrame != null && capFrame!!.text.isNotEmpty()
            val capView = captionView
            if (capView != null) {
                if (wantCaption) {
                    if (capView.visibility != View.VISIBLE) capView.visibility = View.VISIBLE
                    if (capView.text.toString() != capFrame!!.text) {
                        capView.text = capFrame!!.text
                        capView.alpha = 0.35f
                        capView.animate().alpha(1f).setDuration(160).start()
                    }
                } else if (capView.visibility != View.GONE) capView.visibility = View.GONE
            }
            main.removeCallbacks(captionTick)
            // 计时照常跑、只是不给显示：页面收起时岛接当前那张卡，不断句不重叠
            if (capFrame != null && capFrame!!.text.isNotEmpty()) {
                val nextAt = capFrame!!.nextCheckAtMs
                    ?: maxOf(synchronized(IslandState.captionPager) { IslandState.captionPager.lastCardReadAtMs() },
                        IslandState.captionAt + 3500L, IslandState.captionSpeakingAt + 2100L)
                main.postDelayed(captionTick, (nextAt - nowC).coerceIn(120L, 8000L))
            }
            if (wantCaption != captionOn) {
                captionOn = wantCaption
                // 字幕期间形象行/状态文字锁原始内宽142dp居中:岛中心对挖孔,
                // 所以两者屏幕位置跟常态完全一致,只有胶囊底色长出来
                topRowView?.let { it.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                    IslandGeometryPolicy.capsuleHeight(sbHStored, svc.resources.displayMetrics.density)) }
                Log.i(TAG, "caption " + if (captionOn) "expand" else "collapse")
            }
            // 任务面板居中长状:展开240dp宽居中对挖孔,收起150dp;字幕320dp优先
            val wp = winParams; val wmm = wm; val pv = pill
            if (wp != null && wmm != null && pv != null) {
                if (!mayExpand) expanded = false
                // 算法定几何:字实测宽+通话+展开模式,边框常态全在状态栏内
                val textW = label?.paint?.measureText(label?.text?.toString() ?: "")?.toInt() ?: dp(28)
                val expandedW = if (!mayExpand) 0 else if (captionOn) dp(320) else if (expanded) dp(240) else 0
                val geom = IslandGeometryPolicy.compute(svc.resources.displayMetrics.widthPixels,
                    sbHStored, cutLeftStored, cutRightStored,
                    svc.resources.displayMetrics.density, textW, showCall, expandedW)
                geomStored = geom
                topRowView?.let { val capH = IslandGeometryPolicy.capsuleHeight(sbHStored, svc.resources.displayMetrics.density); val av = IslandGeometryPolicy.avatarSize(sbHStored, svc.resources.displayMetrics.density); it.setPadding(((capH-av)/2).coerceAtLeast(dp(4)),0,geom.padRight,0) }
                spacer?.let { if (it.layoutParams.width != geom.spacerWidth)
                    it.layoutParams = LinearLayout.LayoutParams(geom.spacerWidth, dp(1)) }
                label?.let { if (it.layoutParams.width != geom.labelWidth)
                    it.layoutParams = LinearLayout.LayoutParams(geom.labelWidth, LinearLayout.LayoutParams.MATCH_PARENT) }
                pv.setPadding(0, 0, 0, 0)
                // s267常态窗=胶囊(高capH,y=上留白);展开向下长,半径过渡24dp四边R角
                val isExpandedNow = captionOn || (expanded && mayExpand)
                animateRadius(geom.cornerRadius)
                val wantH = if (isExpandedNow)
                    WindowManager.LayoutParams.WRAP_CONTENT else geom.capsuleHeight
                if (wp.height != wantH || wp.y != geom.topInset) {
                    wp.height = wantH; wp.y = geom.topInset
                    try { wmm.updateViewLayout(pv, wp) } catch (ignored: Exception) {} }
                val wantW = widthGate.offer(geom.width, System.currentTimeMillis())
                if ((wp.width != wantW || wp.x != geom.x) && widthAnim?.isRunning != true) {
                    val fromW = wp.width; val fromX = wp.x
                    // 形变期间更新攒着(HyperLyrics屏障):动画结束再跑一轮上最新卡
                    widthAnim?.cancel()
                    widthAnim = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
                        // s267近弹簧ease-out形变,减动效直达
                        duration = if (reduceMotion()) 0 else 380
                        interpolator = android.view.animation.PathInterpolator(0.22f, 1f, 0.36f, 1f)
                        addUpdateListener { a ->
                            val f = a.animatedValue as Float
                            wp.width = (fromW + (wantW - fromW) * f).toInt()
                            wp.x = (fromX + (geom.x - fromX) * f).toInt(); wp.y = geom.topInset
                            try { wmm.updateViewLayout(pv, wp) } catch (ignored: Exception) {}
                        }
                        addListener(object : android.animation.AnimatorListenerAdapter() {
                            override fun onAnimationEnd(animation: android.animation.Animator) { update() }
                        })
                        start()
                    }
                }
                // 触摸带只跟任务面板走,字幕不跟:状态栏能点的范围不白变大,字幕区整窗穿透
                val tp2 = touchParams; val tv2 = touchView
                if (tp2 != null && tv2 != null && (tp2.width != geom.width || tp2.x != geom.x)) {
                    tp2.width = geom.width; tp2.x = geom.x; tp2.y = 0; tp2.height = sbHStored
                    try { wmm.updateViewLayout(tv2, tp2) } catch (ignored: Exception) {}
                }
            }
            scheduleDebounceCheck() // s129待切值成熟时复查,不等下一次推送
            pill?.post { alignTextTouch() }   // 布局落定再对齐文字触摸窗
        }
    }

    /**
     * 任务面板只显示真状态:官方页面此刻那一句,加最近的字幕。
     * 上游这里写死过一份私人待办清单,开源版删了 —— 拿不到状态就老实说。
     */
    private fun taskText(): String {
        val status = IslandState.officialText.trim()
        val caption = IslandState.lastCaptionText.trim()
        return when {
            status.isEmpty() && caption.isEmpty() ->
                "还没读到官方页面状态\n打开 App 里的网页登录后,状态会同步到这里"
            caption.isEmpty() -> status
            status.isEmpty() -> caption.take(240)
            else -> status + "\n\n" + caption.take(240)
        }
    }

    private fun openApp(ctx: Context) {
        try {
            ctx.startActivity(Intent(ctx, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) { Log.w(TAG, "open app", e) }
    }
    fun hide() {
        expanded = false; captionOn = false // s132销毁不残留形态
        main.removeCallbacks(orientTick)
        landscapeHidden = false
        IslandGate.unregister(gateImpl)
        main.post {
            val windowManager = wm
            val pillView = pill
            if (shown && windowManager != null && pillView != null) {
                try { windowManager.removeView(pillView) } catch (ignored: Exception) {}
            }
            val tv = touchView
            if (windowManager != null && tv != null) {
                try { windowManager.removeView(tv) } catch (ignored: Exception) {}
            }
            val ttv = textTouchView
            if (windowManager != null && ttv != null) {
                try { windowManager.removeView(ttv) } catch (ignored: Exception) {}
            }
            avatar?.release(); callAvatar?.release()
            shown = false
            pill = null; hintView = null; touchView = null; touchParams = null; textTouchView = null; textTouchParams = null; avatar = null; callAvatar = null
        }
    }

    companion object {
        private const val TAG = "IslandOverlay"
    }
}
