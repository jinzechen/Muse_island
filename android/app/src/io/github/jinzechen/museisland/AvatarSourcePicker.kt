package io.github.jinzechen.museisland

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

/**
 * 「图案来源」必选项的界面。设置里它排第一行；没选过时主页一打开就把
 * 这张卡递到面前（可以关掉，关掉的话岛上留着提示，不装作选过了）。
 *
 * 三个选项都把后果说清再让使用者点：抓包抓的是他自己登录的官方页面里的
 * 形象、只存这台手机；本地图只读他亲手选的那一张；默认是现画的中性小岛。
 */
object AvatarSourcePicker {
    const val REQUEST_LOCAL_IMAGE = 4101

    private fun dp(a: Activity, v: Int): Int = (v * a.resources.displayMetrics.density).toInt()

    fun summary(ctx: android.content.Context): String = when (AvatarSource.kind(ctx)) {
        AvatarSourceKind.UNSET -> "必选，还没选 · 点这里选一种"
        AvatarSourceKind.CAPTURE -> {
            val n = AvatarSource.capturedClips(ctx).size
            if (n == 0) "图案抓包 · 还没抓到，打开网页登录后自动抓"
            else "图案抓包 · 已抓到 " + n + " 个状态的素材"
        }
        AvatarSourceKind.LOCAL ->
            if (AvatarSource.localFile(ctx) != null) "本地选图 · 用你选的那张图"
            else "本地选图 · 还没选图，点这里选"
        AvatarSourceKind.DEFAULT -> "内置默认 · 现画的中性小岛"
    }

    fun show(a: Activity, onDone: () -> Unit = {}) {
        val cur = AvatarSource.kind(a)
        val box = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(a, 20), dp(a, 8), dp(a, 20), dp(a, 12))
        }
        box.addView(TextView(a).apply {
            text = "灵动岛上的图案从哪来，三选一。随时能改，改完岛当场换。"
            textSize = 13.5f; setTextColor(0xFF98989F.toInt())
            setPadding(0, 0, 0, dp(a, 14))
        })
        lateinit var dialog: AlertDialog
        fun option(kind: AvatarSourceKind, desc: String, act: () -> Unit) {
            val row = LinearLayout(a).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                background = rippleOf(roundedBg(0xFF2C2C2E.toInt(), dp(a, 16).toFloat(),
                    if (kind == cur) IslandColors.YELLOW else 0, if (kind == cur) dp(a, 2) else 0))
                setPadding(dp(a, 16), dp(a, 13), dp(a, 16), dp(a, 13))
                isClickable = true
                contentDescription = kind.title + if (kind == cur) "，当前选的" else ""
                setOnClickListener { dialog.dismiss(); act() }
            }
            val col = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
            col.addView(TextView(a).apply {
                text = kind.title; textSize = 16.5f
                setTextColor(0xFFFFFFFF.toInt()); typeface = Typeface.DEFAULT_BOLD
            })
            col.addView(TextView(a).apply {
                text = desc; textSize = 12.5f; setTextColor(0xFF98989F.toInt())
                setPadding(0, dp(a, 3), 0, 0); setLineSpacing(0f, 1.25f)
            })
            row.addView(col, LinearLayout.LayoutParams(0, -2, 1f))
            if (kind == cur) row.addView(TextView(a).apply {
                text = "✓"; textSize = 18f; setTextColor(IslandColors.YELLOW)
                typeface = Typeface.DEFAULT_BOLD
            })
            box.addView(row, LinearLayout.LayoutParams(-1, -2).apply {
                if (box.childCount > 1) topMargin = dp(a, 10)
            })
        }
        option(AvatarSourceKind.CAPTURE,
            "你自己在 App 里登录官方 Muse 页面，页面把它正在用的形象素材交回来上岛。" +
                "不读 cookies、不导出会话，素材只存这台手机。") {
            AvatarSource.choose(a, AvatarSourceKind.CAPTURE)
            AvatarCapture.resetSeen()
            onDone()
            a.startActivity(Intent(a, WebCapsuleActivity::class.java))
        }
        option(AvatarSourceKind.LOCAL,
            "从手机里选一张你自己的图，所有状态共用。只读你亲手选的那一张，不要相册权限。") {
            val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE); type = "image/*"
            }
            try { a.startActivityForResult(i, REQUEST_LOCAL_IMAGE) }
            catch (e: Exception) {
                Toast.makeText(a, "系统文件选择器打不开", Toast.LENGTH_LONG).show()
            }
        }
        option(AvatarSourceKind.DEFAULT,
            "App 现画的中性小岛：胶囊、声波条和轨道点，节奏跟着状态走。什么都不用准备。") {
            AvatarSource.choose(a, AvatarSourceKind.DEFAULT)
            onDone()
        }
        if (AvatarSource.capturedClips(a).isNotEmpty()) {
            box.addView(TextView(a).apply {
                text = "清掉已抓到的素材，重新抓"
                textSize = 13.5f; setTextColor(IslandColors.YELLOW)
                gravity = Gravity.CENTER; isClickable = true
                setPadding(0, dp(a, 16), 0, dp(a, 4))
                setOnClickListener {
                    dialog.dismiss()
                    AvatarSource.clearCaptured(a)
                    Toast.makeText(a, "清了，下次打开网页会重抓", Toast.LENGTH_SHORT).show()
                    onDone()
                }
            })
        }
        dialog = AlertDialog.Builder(a, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("图案来源（必选）")
            .setView(box)
            .setNegativeButton("先不选") { _, _ -> onDone() }
            .create()
        dialog.show()
    }

    /** MainActivity 的 onActivityResult 转到这里。返回 true = 这次结果归我管。 */
    fun handleResult(a: Activity, requestCode: Int, resultCode: Int, data: Intent?,
                     onDone: () -> Unit): Boolean {
        if (requestCode != REQUEST_LOCAL_IMAGE) return false
        val uri = if (resultCode == Activity.RESULT_OK) data?.data else null
        if (uri == null) {
            // 取消选图不算选过了：原来的来源是什么还是什么
            onDone(); return true
        }
        Thread {
            val err = AvatarSource.importLocal(a, uri)
            a.runOnUiThread {
                Toast.makeText(a, err ?: "图案换成你选的图了", Toast.LENGTH_SHORT).show()
                onDone()
            }
        }.start()
        return true
    }

    /** 助手在 Muse 里的显示名。页面扫描靠它找状态文字，改过名的人在这里填。 */
    fun showAssistantName(a: Activity, onDone: () -> Unit = {}) {
        val input = EditText(a).apply {
            setText(AppConfig.assistantName(a))
            setSelection(text.length)
            hint = "Muse"
            setSingleLine(true)
        }
        val box = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(a, 20), dp(a, 4), dp(a, 20), dp(a, 4))
            addView(TextView(a).apply {
                text = "你在 Muse 里给助手起的名字。没改过就是 Muse；" +
                    "改过名还填 Muse，岛可能找不到状态文字。"
                textSize = 13.5f; setTextColor(0xFF98989F.toInt())
                setPadding(0, 0, 0, dp(a, 10))
            })
            addView(input)
        }
        AlertDialog.Builder(a, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("助手显示名")
            .setView(box)
            .setPositiveButton("保存") { _, _ ->
                AppConfig.setAssistantName(a, input.text.toString())
                WebCapsule.get(a).pushAssistantName()
                onDone()
            }
            .setNegativeButton("取消", null)
            .show()
    }
}
