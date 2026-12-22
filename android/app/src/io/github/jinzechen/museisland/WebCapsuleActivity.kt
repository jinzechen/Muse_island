package io.github.jinzechen.museisland

import android.app.Activity
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 官网胶囊登录页（Apple HIG 胶囊设计语言：22dp 圆角、克制光效）：
 * 用户自己在这里登录 muse.ai 一次，cookie 持久化后常驻 WebView
 * （WebCapsule）实时同步胶囊到岛。助手不代输密码、不读 cookie。
 * 界面纯 Kotlin 原生手写 View。
 */
class WebCapsuleActivity : Activity() {
    private var web: WebView? = null
    private var state: TextView? = null

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(saved: Bundle?) {
        super.onCreate(saved)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF000000.toInt())
        }

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        val title = TextView(this).apply {
            text = "官网胶囊"
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 20f
            typeface = Typeface.DEFAULT_BOLD
        }
        bar.addView(title, LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        state = TextView(this).apply {
            setTextColor(0xFF98989F.toInt())
            textSize = 13f
        }
        bar.addView(state)
        root.addView(bar)

        val hint = TextView(this).apply {
            text = "在这里登录一次 muse.ai，之后灵动岛实时同步官网胶囊的文字和动画。"
            setTextColor(0xFF98989F.toInt())
            textSize = 13f
            setPadding(dp(16), 0, dp(16), dp(12))
        }
        root.addView(hint)

        val wv = WebView(this)
        web = wv
        WebCapsule.configure(wv)
        WebDownload.install(this, wv)   // 登录页以前没装下载监听，点了没反应
        wv.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(view: WebView?,
                    cb: android.webkit.ValueCallback<Array<android.net.Uri>>?,
                    params: WebChromeClient.FileChooserParams?): Boolean {
                return if (cb != null) FilePickerActivity.show(this@WebCapsuleActivity, cb, params) else false
            }
        }
        wv.webViewClient = object : WebViewClient() {
            override fun onPageFinished(v: WebView, url: String) {
                CookieManager.getInstance().flush()
                state?.text = url.replace("https://", "")
                WebCapsule.get(this@WebCapsuleActivity).reload()
            }
        }
        root.addView(wv, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(16), dp(12), dp(16), dp(20))
        }
        actions.gravity = Gravity.CENTER
        val refresh = iconOnlyButton(this, "retry", "刷新官网页面",
            0xFF2C2C2E.toInt(), 0xFFFFFFFF.toInt(), iconDp = 22)
        refresh.setOnClickListener { wv.loadUrl(AppConfig.webHomeUrl(this)) }
        actions.addView(refresh, LinearLayout.LayoutParams(dp(56), dp(56)))
        val done = iconOnlyButton(this, "check", "完成，关闭登录页",
            IslandColors.YELLOW, android.graphics.Color.BLACK, iconDp = 24, stroke = 0)
        done.setOnClickListener { finish() }
        actions.addView(done, LinearLayout.LayoutParams(dp(56), dp(56)).apply {
            leftMargin = dp(20) })
        root.addView(actions)

        setContentView(root)
        wv.loadUrl(AppConfig.webHomeUrl(this))
    }

    override fun onPause() {
        CookieManager.getInstance().flush()
        super.onPause()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        val wv = web
        if (wv != null && wv.canGoBack()) wv.goBack()
        else super.onBackPressed()
    }
}
