package com.nailong.shell

import android.content.Context
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

/**
 * B 套布局（2026-12-21 14:26 用户拍板）：当前画面优先，面板占屏约
 * 64.4%，上面 35.6% 是活着的当前 App 原色不遮，标题和头两张卡都在，
 * 一眼知道自己站在哪个 App 里。只比旧版大一点，多出来的正好装电平区。
 *
 * 三键钉死是结构，不是排版运气：
 * 1. 通话坞 [NailongCallDock] 压根不在面板的树里，它是会话根的独立
 *    子 View，锚死底部、固定 78dp、elevation 24。面板里的任何内容
 *    变长、键盘、圈选残留层（elevation 0）都挤不到它，也盖不住它。
 * 2. 面板里只有对话视口是弹性的（权重 1 吃剩余），其余全是固定高。
 *    空间不够先缩对话，再收动作排、压矮电平，顺序写死在 [applyInsets]。
 * 3. 键盘弹起时面板和坞按同一个 bottomBase 整组骑到键盘上沿，面板
 *    顶边被夹住不许出屏，少掉的高度全从对话视口里扣。
 *
 * 收官段控件全是纯图标（预览 1，用户全认得出）：头行日志/网页/收起
 * 三颗小圆，中间笔圈/看窗口/提取屏幕文字/录音一排圆钮，字只在
 * 字幕、气泡、打字和状态里。
 */

class PanelActions(
    val onCollapse: () -> Unit = {},
    val onWeb: () -> Unit = {},
    val onCrop: () -> Unit = {},
    val onAnalyzeWindow: () -> Unit = {},
    val onExtract: () -> Unit = {},
    val onToggleRecording: () -> Unit = {},
    val onScreenRecord: () -> Unit = {},
    val onLog: (() -> Unit)? = null,
    val onPlus: (() -> Unit)? = null,
    val onSend: (String) -> Unit = {},
    val onRetryBanner: () -> Unit = {},
    val onInteract: () -> Unit = {}
)

class DockActions(
    val onHold: () -> Unit = {},
    val onMute: () -> Unit = {},
    val onHangUp: () -> Unit = {},
    /** v50 挂断留页文字态：坞变重新通话/收起。 */
    val onRedial: () -> Unit = {},
    /** 点坞身：网页态回长按页的回路（15:49 只剩坞没回路的补法）。 */
    val onExpand: () -> Unit = {},
    /** 从坞上滑：收起成岛。用户定的，两边边缘往里都是返回，收起不抢返回，
     *  靠点面板外面或这记上滑。 */
    val onSwipeUp: () -> Unit = {},
    val onInteract: () -> Unit = {}
)

object PanelMetrics {
    const val SHEET_FRACTION = 0.54f // Siri紧凑底卡约半屏
    const val DOCK_H_DP = 68 // s154
    const val DOCK_BOTTOM_DP = 10 // s154     // 距 bottomBase
    const val INPUT_H_DP = 52 // s154
    const val GAP_DP = 10
    const val WEB_ENERGY_H_DP = 56   // 网页态坞上方能量条的条带,网页下沿让出它

    /** 键盘优先；导航栏只有三键那种真占地方的才算，手势条不许把面板顶起来。 */
    fun bottomBase(ctx: Context, ime: Int, nav: Int): Int =
        maxOf(ime, if (nav > ctx.dp(24)) nav else 0)
}

internal fun pressFeedback(v: View, onInteract: () -> Unit) {
    onInteract()
    v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
    v.animate().scaleX(0.95f).scaleY(0.95f).setDuration(70)
        .setInterpolator(DecelerateInterpolator())
        .withEndAction {
            v.animate().scaleX(1f).scaleY(1f).setDuration(240)
                .setInterpolator(OvershootInterpolator(1.4f)).start()
        }.start()
}

class NailongPanel(ctx: Context, private val actions: PanelActions) : FrameLayout(ctx) {

    val chat = ChatStreamView(ctx)
    val energyBar = WaveformView(ctx)
    val avatar = AvatarVideoView(ctx)
    val input: EditText
    val mdPreview = MdPreviewView(ctx)

    private val content = LinearLayout(ctx)
    private val header = LinearLayout(ctx)
    private val statusDot = View(ctx)
    private val statusText = TextView(ctx)
    private val statusTextGate = StableGate<String>(800) // s130状态文字最小驻留800ms
    private val subText = TextView(ctx)
    private val banner = LinearLayout(ctx)
    private val bannerText = TextView(ctx)
    private val bannerRetry: Button
    private val bannerWeb: Button
    private val logBtn: Button?
    private var crashUnread = false
    private val actionRow = LinearLayout(ctx)
    private val recordingBtn: Button
    private val screenRecordBtn: Button
    private val inputRow = LinearLayout(ctx)

    private var screenH = 0
    private var inCallSince = 0L
    private var warnedConnecting = false
    private var keyboardMode = false
    private var callEndedNotice = false
    fun setCallEnded(on: Boolean) { callEndedNotice = on }

    init {
        isClickable = true
        elevation = dp(8).toFloat()
        addView(FrostedView(ctx, 36f), LayoutParams(
            LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        content.orientation = LinearLayout.VERTICAL
        content.setPadding(dp(16), dp(4), dp(16), 0) // s154
        addView(content, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        val handle = View(ctx).apply {
            background = roundedBg(NailongColors.withAlpha(Color.WHITE, 90), dp(3).toFloat())
        }
        content.addView(handle, LinearLayout.LayoutParams(dp(40), dp(5)).apply {
            gravity = Gravity.CENTER_HORIZONTAL; bottomMargin = dp(4)
        })

        // 头行：奶龙 + 唯一一处状态 + 网页/收起。奶龙下面不再写第二行状态
        header.orientation = LinearLayout.HORIZONTAL
        header.gravity = Gravity.CENTER_VERTICAL
        avatar.contentDescription = "奶龙"
        header.addView(avatar, LinearLayout.LayoutParams(dp(48), dp(48))) // s154头像瘦身标题不换行
        val statusCol = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), 0, dp(4), 0)
        }
        val statusLine = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        }
        statusDot.background = roundedBg(NailongColors.BASELINE_GRAY, dp(5).toFloat())
        statusLine.addView(statusDot, LinearLayout.LayoutParams(dp(9), dp(9)).apply {
            rightMargin = dp(9)
        })
        statusText.apply {
            text = "奶龙"          // 第一帧还没真状态时就只说名字，不预支「正在接通」
            textSize = AppleTokens.HEADLINE; // s119 Headline17 setTextColor(NailongColors.TEXT); isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        statusLine.addView(statusText, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        statusCol.addView(statusLine)
        subText.apply {
            textSize = 13f; setTextColor(NailongColors.TEXT_SEC); isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END; setPadding(dp(18), dp(3), 0, 0)
        }
        statusCol.addView(subText)
        header.addView(statusCol, LinearLayout.LayoutParams(0,
            LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        // 头行三颗小圆（预览 1）：日志时间线、地球、向下箭头，控件一个字没有
        fun headBtn(icon: String, desc: String, act: () -> Unit): Button {
            val b = iconOnlyButton(ctx, icon, desc, iconDp = 19) // s154图标小命中44不变
            b.layoutParams = LinearLayout.LayoutParams(dp(44), dp(44)).apply { leftMargin = dp(4) }
            b.setOnClickListener { pressFeedback(it, actions.onInteract); act() }
            return b
        }
        logBtn = if (actions.onLog != null) {
            val lb = headBtn("log", "运行日志，能翻、能一键发到会话") { actions.onLog.invoke() }
            header.addView(lb); lb
        } else null
        header.addView(headBtn("globe", "露出官网网页，通话不断") { actions.onWeb() })
        header.addView(headBtn("chevron-down", "收起页面，通话转到灵动岛继续") { actions.onCollapse() })
        content.addView(header, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(60))) // s154头行瘦身

        // 加载/错误横幅：只吃对话的高度，官网灰白错误页到不了用户眼前
        banner.orientation = LinearLayout.VERTICAL
        banner.background = roundedBg(NailongColors.GLASS_FILL, dp(18).toFloat(),
            NailongColors.BORDER_SOFT, dp(1))
        banner.setPadding(dp(16), dp(12), dp(16), dp(12))
        banner.visibility = GONE
        bannerText.apply {
            textSize = AppleTokens.SUBHEAD; // s119 Subhead15 setTextColor(NailongColors.TEXT); setLineSpacing(0f, 1.3f)
        }
        banner.addView(bannerText)
        bannerRetry = iconOnlyButton(ctx, "retry", "立刻再试一次", NailongColors.YELLOW, Color.BLACK, stroke = 0)
        bannerRetry.visibility = GONE
        bannerRetry.setOnClickListener { pressFeedback(it, actions.onInteract); actions.onRetryBanner() }
        bannerWeb = iconOnlyButton(ctx, "globe", "打开网页", NailongColors.GRAY_BTN, NailongColors.TEXT)
        bannerWeb.visibility = GONE
        bannerWeb.setOnClickListener { pressFeedback(it, actions.onInteract); actions.onWeb() }
        val bannerRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        bannerRow.addView(bannerRetry, LinearLayout.LayoutParams(dp(44), dp(44)))
        bannerRow.addView(bannerWeb, LinearLayout.LayoutParams(dp(44), dp(44)).apply {
            leftMargin = dp(10)
        })
        banner.addView(bannerRow, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(10)
        })
        content.addView(banner, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(6); bottomMargin = dp(4)
        })

        // 唯一弹性区：对话视口。长回复在里面滚，其余全固定高
        content.addView(chat, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        content.addView(energyBar, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(36)).apply { topMargin = dp(2) }) // s154能量条压矮

        // 中间一排圆钮（预览 1 的那排，录音转文字那颗按用户更正没了）：
        // 笔圈、看当前窗口、提取当前屏幕文字、录音开关。「更多」展开排
        // 删了——提取文字是正经功能，不该藏在第二层；日志在头行。
        actionRow.orientation = LinearLayout.HORIZONTAL
        actionRow.gravity = Gravity.CENTER
        fun round(icon: String, desc: String, act: () -> Unit): Button {
            val btn = iconOnlyButton(ctx, icon, desc, iconDp = 22) // s154
            btn.setOnClickListener { pressFeedback(it, actions.onInteract); act() }
            return btn
        }
        val crop = round("lasso", "圈选分析，圈一块松手就传") { actions.onCrop() }
        val look = round("eye-screen", "看当前窗口，现截一张进对话") { actions.onAnalyzeWindow() }
        val extract = round("screen-text",
            "提取当前屏幕文字，点了才读当下这一屏，结果进对话流") { actions.onExtract() }
        recordingBtn = round("record-pause", "暂停守护录音") { actions.onToggleRecording() }
        // s173 录屏钮:与守护录音分开,红点屏框;录制中变红方块+计时
        screenRecordBtn = round("screen-record", "录屏，点一下开始录，录完发到长按页") { actions.onScreenRecord() }
        for ((i, btn) in listOf(crop, look, extract, screenRecordBtn, recordingBtn).withIndex()) {
            actionRow.addView(btn, LinearLayout.LayoutParams(dp(48), dp(48)).apply { // s154命中48≥44
                if (i > 0) leftMargin = dp(14)
            })
        }
        ScreenRecordState.addListener { refreshScreenRecordBtn() }
        refreshScreenRecordBtn()
        content.addView(actionRow, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(48)).apply { topMargin = dp(4) }) // s154

        // 输入胶囊：锚在面板底部、通话坞正上方，键盘来时整组一起骑上去。
        // 里面只有加号、打字、发送——电平点阵删了，波形不进输入框
        inputRow.orientation = LinearLayout.HORIZONTAL
        inputRow.gravity = Gravity.CENTER_VERTICAL
        inputRow.background = roundedBg(NailongColors.GLASS_FILL, dp(26).toFloat(),
            NailongColors.BORDER_SOFT, dp(1))
        inputRow.setPadding(dp(6), dp(4), dp(6), dp(4))
        inputRow.setOnClickListener { showKeyboard() }
        if (actions.onPlus != null) {
            val plus = iconOnlyButton(ctx, "plus", "选照片或文件发给奶龙", NailongColors.GRAY_BTN, NailongColors.TEXT, iconDp = 22)
            plus.setOnClickListener { pressFeedback(it, actions.onInteract); actions.onPlus.invoke() }
            inputRow.addView(plus, LinearLayout.LayoutParams(dp(44), dp(44)))
        }
        input = EditText(ctx).apply {
            hint = "打字和奶龙说话"
            setHintTextColor(NailongColors.TEXT_TER)
            setTextColor(NailongColors.TEXT); textSize = AppleTokens.BODY // s119 Body17
            // s70:单行横滚截字（帧证：长句左半截没了）。多行最多3行，
            // 输入胶囊向上长高，字全露；发送仍走发送钮/IME send
            isSingleLine = false; maxLines = 3; minLines = 1
            imeOptions = EditorInfo.IME_ACTION_SEND or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            background = null
            setPadding(dp(12), dp(8), dp(8), dp(8))
            minHeight = dp(46)
            isFocusable = true; isFocusableInTouchMode = true
            setOnClickListener { showKeyboard() }
            setOnFocusChangeListener { _, has -> if (has) showKeyboard() }
            setOnEditorActionListener { _, id, _ ->
                if (id == EditorInfo.IME_ACTION_SEND) { submitInput(); true } else false
            }
        }
        inputRow.addView(input, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val send = iconOnlyButton(ctx, "send", "发送", NailongColors.YELLOW, Color.BLACK, iconDp = 22, stroke = 0)
        send.setOnClickListener { pressFeedback(it, actions.onInteract); submitInput() }
        inputRow.addView(send, LinearLayout.LayoutParams(dp(44), dp(44)))
        addView(inputRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.BOTTOM; leftMargin = dp(16); rightMargin = dp(16)
        })
        inputRow.addOnLayoutChangeListener { _, _, top, _, bottom, _, oTop, _, oBottom ->
            if (bottom - top != oBottom - oTop) { // 输入长高，对话让位同步
                val clp = content.layoutParams as LayoutParams
                val ilp = inputRow.layoutParams as LayoutParams
                clp.bottomMargin = ilp.bottomMargin + (bottom - top) + dp(6)
                content.layoutParams = clp
            }
        }
        addView(mdPreview, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        mdPreview.onClose = { mdPreview.hide() }
        layoutContent(keyboard = false, sheetBottomGap = dp(8))
    }

    fun showKeyboard() {
        requestFocus()
        post {
            try {
                val imm = context.getSystemService(android.content.Context.INPUT_METHOD_SERVICE)
                    as android.view.inputmethod.InputMethodManager
                imm.showSoftInput(input, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
                RunLog.i("按钮", "输入框点按→请求键盘 focus=" + input.hasFocus())
            } catch (e: Exception) { RunLog.w("按钮", "键盘没拉起来:" + e.message) }
        }
    }
    private fun submitInput() {
        val t = input.text.toString().trim()
        if (t.isEmpty()) {
            input.hint = "先打字再发送…"
            RunLog.i("按钮", "你点了发送，但框里是空的，我什么都没发")
            return
        }
        // 不在这里清框（十四问集成）：送达队列落盘成功了 Session 才清，
        // 落盘失败原文必须留在框里。旧写法先清先画气泡，丢了也看不出来
        actions.onSend(t)
    }

    // ---------- 几何 ----------

    /**
     * 唯一改几何的口。协调者在根 insets 监听里把同一个 ime/nav 同时喂给
     * 面板和通话坞，两边按同一个 bottomBase 算，永远对得齐。
     */
    fun applyInsets(screenHeightPx: Int, ime: Int, nav: Int) {
        if (screenHeightPx > 0) screenH = screenHeightPx
        if (screenH <= 0) screenH = resources.displayMetrics.heightPixels
        val base = PanelMetrics.bottomBase(context, ime, nav)
        val keyboard = ime > dp(80)
        val sheetBottomGap = if (keyboard) 0 else dp(12)
        var height = (screenH * PanelMetrics.SHEET_FRACTION).toInt() - sheetBottomGap
        if (keyboard) {
            // 顶边夹在状态栏下面：少掉的高度从对话里扣，输入和坞纹丝不动
            val maxHeight = screenH - base - dp(40)
            height = minOf(height + dp(8), maxHeight).coerceAtLeast(dp(280))
        }
        val lp = (layoutParams as? LayoutParams) ?: LayoutParams(LayoutParams.MATCH_PARENT, height)
        lp.width = LayoutParams.MATCH_PARENT; lp.height = height
        lp.gravity = Gravity.BOTTOM
        lp.leftMargin = dp(12); lp.rightMargin = dp(12)
        lp.bottomMargin = base + sheetBottomGap
        layoutParams = lp
        if (keyboard != keyboardMode) {
            keyboardMode = keyboard
            RunLog.i("布局", "键盘态=" + keyboard + " ime=" + ime + " nav=" + nav +
                " 面板高=" + height + "px（收动作排、压电平，输入加通话坞骑在键盘上）")
        }
        layoutContent(keyboard, sheetBottomGap)
    }

    private fun layoutContent(keyboard: Boolean, sheetBottomGap: Int) {
        // v50 键盘让位:键盘起能量条+动作排整排 GONE(不是压矮),
        // 输入行贴键盘上沿、不给通话坞留座(坞在会话层同步 GONE);
        // 键盘落下整套恢复。HIG virtual-keyboards:重要界面保持可见。
        actionRow.visibility = if (keyboard) GONE else VISIBLE
        energyBar.visibility = if (keyboard) GONE else VISIBLE
        (energyBar.layoutParams as LinearLayout.LayoutParams).height = dp(36) // s154
        (header.layoutParams as LinearLayout.LayoutParams).height = dp(if (keyboard) 56 else 60) // s154
        (avatar.layoutParams as LinearLayout.LayoutParams).apply {
            width = dp(if (keyboard) 44 else 48); height = width // s154
        }
        // 坞在面板外面，面板底部给它留座：输入锚在坞正上方，内容再让开输入
        val dockTopFromSheetBottom = dp(PanelMetrics.DOCK_BOTTOM_DP + PanelMetrics.DOCK_H_DP) -
            sheetBottomGap
        val inputLp = inputRow.layoutParams as LayoutParams
        inputLp.bottomMargin = if (keyboard) dp(8)
            else dockTopFromSheetBottom + dp(PanelMetrics.GAP_DP)
        inputRow.layoutParams = inputLp
        val contentLp = content.layoutParams as LayoutParams
        contentLp.bottomMargin = inputLp.bottomMargin + dp(PanelMetrics.INPUT_H_DP + 6)
        content.layoutParams = contentLp
        requestLayout()
    }

    fun boundsInParent(): Rect = Rect(left, top, right, bottom)

    /** 320ms 量级弹簧入场：光先到（它一直在），面板后起，可打断。 */
    fun playEntrance() {
        val reduced = try {
            Settings.Global.getFloat(context.contentResolver,
                Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
        } catch (e: Exception) { false }
        animate().cancel()
        if (reduced) { translationY = 0f; alpha = 1f; return }
        translationY = dp(46).toFloat(); alpha = 0f
        animate().translationY(0f).alpha(1f).setDuration(330)
            .setInterpolator(OvershootInterpolator(0.9f)).start()
    }

    // ---------- 状态 ----------

    /**
     * 状态只有这一处一句话，文字原样用 NailongPhase 的判定（用户夸过
     * 精准，只换长相）。副行只报计时和能干什么，不再抄第二份状态。
     * 通话中出现「正在接通」是结构上拦死的，拦到了还记一行日志。
     */
    fun update(snap: PhaseSnapshot) {
        val now = System.currentTimeMillis()
        if (snap.inCall && inCallSince == 0L) inCallSince = now
        if (!snap.inCall) { inCallSince = 0L; warnedConnecting = false }
        var label = snap.label.ifEmpty { "奶龙" }
        if (snap.inCall && label.contains("正在接通")) {
            if (!warnedConnecting) {
                warnedConnecting = true
                RunLog.w("布局", "通话中收到「正在接通奶龙…」，界面拦下改报通话中；" +
                    "phase=" + snap.phase + " levelsFresh=" + snap.levelsFresh)
            }
            label = "通话中"
        }
        // 头行只有约110dp给字(奶龙+三颗44钮):长句必截断(19:02「在听…」)。
        // 显示层用短词,判定本身没动
        label = when {
            label.startsWith("在听") -> "在听"
            label.startsWith("正在接通") -> "正在接通"
            label.startsWith("正在看") -> "正在看窗口"
            label.contains("静音") -> "静音了"
            label.startsWith("奶龙在说") || label.startsWith("在说") -> "奶龙在说"
            label.startsWith("官网还没连上") -> "还没连上"
            label.startsWith("暂停中") -> "暂停中"
            label.startsWith("通话接通了") -> "接通了"
            label.length > 7 -> label.take(7)
            else -> label.removeSuffix("…")
        }
        if (callEndedNotice && !snap.inCall) label = "通话已结束"
        val shownLabel = statusTextGate.offer(label, now)
        if (statusText.text.toString() != shownLabel) statusText.text = shownLabel // 同文不重绘
        val dotColor = if (snap.inCall || snap.phase == Phase.CONNECTING) NailongColors.YELLOW
            else NailongColors.BASELINE_GRAY
        if (statusDot.tag != dotColor) {
            statusDot.tag = dotColor
            statusDot.background = roundedBg(dotColor, dp(5).toFloat())
        }
        val sub = when {
            snap.inCall && inCallSince > 0 -> {
                val s = (now - inCallSince) / 1000
                String.format("通话 %d:%02d", s / 60, s % 60)
            }
            snap.phase == Phase.CONNECTING -> "连上就开口"
            callEndedNotice -> "可打字，或点重新通话"
            else -> "能打字、能圈选"
        }
        if (subText.text.toString() != sub) subText.text = sub
        FrostedBackdrop.offer(AssistCapture.screenshot)   // 身份比对，换图才重算
    }

    fun setBanner(text: String?, showRetry: Boolean = false, showWeb: Boolean = false) {
        if (text.isNullOrEmpty()) { banner.visibility = GONE; return }
        banner.visibility = VISIBLE
        if (bannerText.text.toString() != text) bannerText.text = text
        bannerRetry.visibility = if (showRetry) VISIBLE else GONE
        bannerWeb.visibility = if (showWeb) VISIBLE else GONE
    }

    /** 未读崩溃时日志入口描一圈黄，不弹窗、也不加字。 */
    fun markCrashUnread(on: Boolean) {
        if (crashUnread == on) return; crashUnread = on
        val b = logBtn ?: return
        b.background = rippleOf(roundedBg(NailongColors.GLASS_FILL, dp(999).toFloat(),
            if (on) NailongColors.YELLOW else NailongColors.BORDER_SOFT, dp(if (on) 2 else 1)))
        b.contentDescription = if (on) "运行日志，有一次崩溃没看" else "运行日志，能翻、能一键发到会话"
    }

    fun refreshScreenRecordBtn() {
        val rec = ScreenRecordState.recording
        setButtonIcon(screenRecordBtn, if (rec) "screen-stop" else "screen-record",
            NailongColors.TEXT, 22)
        screenRecordBtn.text = if (rec) ScreenRecordState.elapsedText() else ""
        screenRecordBtn.textSize = 10f
        screenRecordBtn.setTextColor(NailongColors.RED)
        screenRecordBtn.contentDescription = if (rec)
            "录屏中 " + ScreenRecordState.elapsedText() + "，点这里停止并发送"
            else "录屏，点一下开始录，录完发到长按页"
    }

    fun setRecordingPaused(paused: Boolean) {
        // 形态跟真状态走：暂停着是实心录音点（点了恢复），录着是暂停形
        setButtonIcon(recordingBtn, if (paused) "record" else "record-pause",
            NailongColors.TEXT, 22)
        recordingBtn.contentDescription = if (paused) "录音暂停着，点这里恢复录音" else "暂停守护录音"
    }
}

/**
 * 通话坞：暂停听、静音、挂断，独立于面板的固定件。
 *
 * 挂在会话根上、elevation 24（圈选层 0、面板 8）；圈选态它跟面板
 * 一起隐身（用户定的，只留原屏和笔迹），残留层就算没清干净也压不住
 * 它、吃不到它的触摸。挂断独占三色的红，暂停和静音中性，开着时换
 * 白底黑字加字说清，不加新颜色。三键触控高 56dp。
 */
class NailongCallDock(ctx: Context, private val actions: DockActions) : FrameLayout(ctx) {
    private val holdBtn: Button
    private val muteBtn: Button
    private val hangBtn: Button
    private var holdOn = false
    private var muted = false
    private var textMode = false

    init {
        elevation = dp(24).toFloat()
        isClickable = true
        addView(FrostedView(ctx, 30f).apply { extraDim = 80 }, LayoutParams(
            LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER
            setPadding(dp(8), dp(8), dp(8), dp(8)) // s154坞瘦身
        }
        // 预览 1 的坞：暂停、静音两颗灰圆，挂断是稍大的红圆拉开一点
        holdBtn = iconOnlyButton(ctx, "pause", "暂停听，通话还连着",
            NailongColors.GRAY_BTN, NailongColors.TEXT, iconDp = 24)
        muteBtn = iconOnlyButton(ctx, "mic-off", "静音，只关你的麦",
            NailongColors.GRAY_BTN, NailongColors.TEXT, iconDp = 24)
        hangBtn = iconOnlyButton(ctx, "phone-down", "挂断通话",
            NailongColors.RED, Color.WHITE, iconDp = 28, stroke = 0)
        holdBtn.setOnClickListener { pressFeedback(it, actions.onInteract); if (textMode) actions.onRedial() else actions.onHold() }
        muteBtn.setOnClickListener { pressFeedback(it, actions.onInteract); if (textMode) actions.onSwipeUp() else actions.onMute() }
        hangBtn.setOnClickListener { pressFeedback(it, actions.onInteract); actions.onHangUp() }
        row.gravity = Gravity.CENTER
        // v30 三键居中对称(用户:看着强迫症犯了):三颗同径56dp、等距36dp,
        // 静音正落在坞心。旧版静音左右距28/44、挂断60dp,整组偏心。
        // 坞身空白点击回长按页的区域不变(坞尺寸/位置没动)。
        row.addView(holdBtn, LinearLayout.LayoutParams(dp(52), dp(52)))
        row.addView(muteBtn, LinearLayout.LayoutParams(dp(52), dp(52)).apply {
            leftMargin = dp(36); rightMargin = dp(36)
        })
        row.addView(hangBtn, LinearLayout.LayoutParams(dp(52), dp(52)))
        addView(row, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    // ---- 坞身点击回长按页 / 上滑收起成岛 ----
    // 三键占了大半个坞，光靠坞身空白处点击不够：上滑在拦截层认，手指
    // 从任何一颗键上起手往上滑够了都算上滑，那颗键收到 CANCEL 不会误触。
    // 阈值 40dp 且纵向压过横向，正常点按的抖动到不了
    private var downX = 0f
    private var downY = 0f
    private var expanding = false

    override fun onInterceptTouchEvent(e: android.view.MotionEvent): Boolean {
        when (e.actionMasked) {
            android.view.MotionEvent.ACTION_DOWN -> {
                downX = e.x; downY = e.y; expanding = false
            }
            android.view.MotionEvent.ACTION_MOVE -> {
                val dy = downY - e.y
                if (dy > dp(40) && dy > kotlin.math.abs(e.x - downX)) {
                    expanding = true; return true
                }
            }
        }
        return false
    }

    override fun onTouchEvent(e: android.view.MotionEvent): Boolean {
        when (e.actionMasked) {
            android.view.MotionEvent.ACTION_DOWN -> { downX = e.x; downY = e.y }
            android.view.MotionEvent.ACTION_UP -> {
                val moved = maxOf(kotlin.math.abs(e.x - downX), kotlin.math.abs(e.y - downY))
                if (expanding || moved < dp(12)) {
                    actions.onInteract()
                    performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    // 上滑收起成岛（用户定的收法），点坞身回长按页，两件事分开
                    if (expanding) actions.onSwipeUp() else actions.onExpand()
                }
                expanding = false
            }
            android.view.MotionEvent.ACTION_CANCEL -> expanding = false
        }
        return true
    }

    fun applyInsets(ime: Int, nav: Int) {
        val base = PanelMetrics.bottomBase(context, ime, nav)
        val lp = (layoutParams as? LayoutParams)
            ?: LayoutParams(LayoutParams.MATCH_PARENT, dp(PanelMetrics.DOCK_H_DP))
        lp.width = LayoutParams.MATCH_PARENT
        lp.height = dp(PanelMetrics.DOCK_H_DP)
        lp.gravity = Gravity.BOTTOM
        lp.leftMargin = dp(16); lp.rightMargin = dp(16)
        lp.bottomMargin = base + dp(PanelMetrics.DOCK_BOTTOM_DP)
        layoutParams = lp
    }

    fun boundsInParent(): Rect = Rect(left, top, right, bottom)

    /** 形态跟真状态走，协调者切完音频轨再调，不在点击里自己预支。 */
    fun setHold(on: Boolean) {
        if (textMode) { holdOn = on; return }
        if (holdOn == on) return; holdOn = on
        restyle(holdBtn, if (on) "play" else "pause", on)
        holdBtn.contentDescription = if (on) "已暂停，点这里继续听" else "暂停听，通话还连着"
    }

    fun setMuted(on: Boolean) {
        if (textMode) { muted = on; return }
        if (muted == on) return; muted = on
        restyle(muteBtn, "mic-off", on)
        muteBtn.contentDescription = if (on) "已静音，点这里开麦" else "静音，只关你的麦"
    }

    /** v50 挂断留页：坞变「重新通话 / 收起」，挂断键收起；通话回来三键复原。 */
    fun setTextMode(on: Boolean) {
        if (textMode == on) return; textMode = on
        hangBtn.visibility = if (on) GONE else VISIBLE
        (muteBtn.layoutParams as? LinearLayout.LayoutParams)?.let {
            it.rightMargin = if (on) 0 else dp(36); muteBtn.layoutParams = it }
        if (on) {
            restyle(holdBtn, "phone", false)
            holdBtn.contentDescription = "重新通话"
            restyle(muteBtn, "chevron-down", false)
            muteBtn.contentDescription = "收起页面"
        } else {
            holdOn = !holdOn; setHold(!holdOn)   // 强制重画图标
            muted = !muted; setMuted(!muted)
        }
        requestLayout()
    }
    fun isTextMode(): Boolean = textMode

    fun syncFromPhase() { setHold(NailongPhase.holdOn); setMuted(NailongPhase.micMuted) }

    private fun restyle(b: Button, icon: String, active: Boolean) {
        // 开着时白底黑图标，状态靠形态说清，不加新颜色、也不加字
        val fg = if (active) Color.BLACK else NailongColors.TEXT
        b.background = rippleOf(roundedBg(
            if (active) Color.WHITE else NailongColors.GRAY_BTN,
            dp(999).toFloat(), if (active) 0 else NailongColors.BORDER_SOFT, dp(1)))
        setButtonIcon(b, icon, fg, 24)
    }
}
