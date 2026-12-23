package com.nailong.shell

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.util.Base64
import android.util.Log
import android.webkit.CookieManager
import android.widget.EditText
import android.widget.Toast
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * .muse-account 账号包导入（格式参考开源 muse-android，MIT 许可，
 * docs/protocols/account-transfer-v1.md 冻结协议，只读学习后自写实现）。
 * 用户选文件 → APP 内自己输迁移密码 → 预览确认（只显示账号名/Cookie 条数，
 * 不显示值）→ 写入内置 WebView 的 CookieManager 并 flush。
 * 密码/Cookie 不经聊天、不落日志、不上传服务器、不写临时文件。
 */
class AccountImportActivity : Activity() {
    private var pendingBytes: ByteArray? = null

    override fun onCreate(saved: Bundle?) {
        super.onCreate(saved)
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        startActivityForResult(i, REQ_PICK)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        super.onActivityResult(req, res, data)
        if (req != REQ_PICK || res != RESULT_OK) { finish(); return }
        val uri: Uri = data?.data ?: run { finish(); return }
        Thread {
            try {
                val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
                        ?: throw IllegalStateException("读不到文件")
                if (bytes.size > 6_291_456) throw IllegalStateException("文件过大")
                pendingBytes = bytes
                runOnUiThread { askPassword() }
            } catch (e: Exception) {
                runOnUiThread { toast("读取失败：" + e.message); finish() }
            }
        }.start()
    }

    private fun askPassword() {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            hint = "迁移密码"
        }
        AlertDialog.Builder(this)
                .setTitle("导入账号包")
                .setMessage("输入导出时设置的迁移密码。密码只在本机解密，不保存、不上传。")
                .setView(input)
                .setPositiveButton("解密预览") { _, _ ->
                    val pw = input.text.toString().toCharArray()
                    input.text.clear()
                    decrypt(pw)
                }
                .setNegativeButton("取消") { _, _ -> finish() }
                .setOnCancelListener { finish() }
                .show()
    }

    private fun decrypt(pw: CharArray) {
        val bytes = pendingBytes ?: run { finish(); return }
        Thread {
            var key: ByteArray? = null
            var plain: ByteArray? = null
            try {
                val text = String(bytes, StandardCharsets.UTF_8)
                val env = JSONObject(text)
                require(env.getString("format") == "muse-account-transfer") { "格式不对" }
                require(env.getInt("version") == 1) { "版本不支持" }
                require(env.getString("kdf") == "PBKDF2-HMAC-SHA256") { "KDF 不支持" }
                require(env.getInt("iterations") == 600_000) { "迭代次数不对" }
                require(env.getString("cipher") == "AES-256-GCM") { "加密方式不支持" }
                val salt = Base64.decode(env.getString("salt"), Base64.DEFAULT)
                val nonce = Base64.decode(env.getString("nonce"), Base64.DEFAULT)
                val ct = Base64.decode(env.getString("ciphertext"), Base64.DEFAULT)
                require(salt.size == 16 && nonce.size == 12 && ct.size >= 17) { "包损坏" }
                val spec = PBEKeySpec(pw, salt, 600_000, 256)
                key = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                        .generateSecret(spec).encoded
                spec.clearPassword()
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"),
                        GCMParameterSpec(128, nonce))
                cipher.updateAAD(AAD)
                plain = cipher.doFinal(ct)
                val payload = JSONObject(String(plain, StandardCharsets.UTF_8))
                require(payload.getString("format") == "muse-account-payload") { "载荷格式不对" }
                val accounts = payload.getJSONArray("accounts")
                require(accounts.length() in 1..32) { "账号数不对" }
                val preview = StringBuilder()
                var totalCookies = 0
                for (i in 0 until accounts.length()) {
                    val a = accounts.getJSONObject(i)
                    val items = a.getJSONObject("cookies").getJSONArray("items")
                    totalCookies += items.length()
                    preview.append("账号：").append(a.optString("name", "未命名"))
                            .append("（Cookie ").append(items.length()).append(" 条）\n")
                }
                runOnUiThread { confirmImport(payload, preview.toString(), totalCookies) }
            } catch (e: Exception) {
                // 密码错与包损坏不可区分，不回显细节
                Log.w(TAG, "import decrypt failed: " + e.javaClass.simpleName)
                runOnUiThread { toast("解密失败：密码不对或文件损坏"); finish() }
            } finally {
                pw.fill(0.toChar())
                key?.fill(0)
                plain?.fill(0)
                pendingBytes?.fill(0)
                pendingBytes = null
            }
        }.start()
    }

    private fun confirmImport(payload: JSONObject, preview: String, total: Int) {
        AlertDialog.Builder(this)
                .setTitle("确认导入")
                .setMessage(preview + "\n将写入内置网页壳的 Cookie（共 " + total +
                        " 条），之后灵动岛同步官网胶囊。")
                .setPositiveButton("导入") { _, _ -> writeCookies(payload) }
                .setNegativeButton("取消") { _, _ -> finish() }
                .setOnCancelListener { finish() }
                .show()
    }

    private fun writeCookies(payload: JSONObject) {
        try {
            val cm = CookieManager.getInstance()
            cm.setAcceptCookie(true)
            val accounts = payload.getJSONArray("accounts")
            var written = 0
            for (i in 0 until accounts.length()) {
                val items = accounts.getJSONObject(i)
                        .getJSONObject("cookies").getJSONArray("items")
                for (j in 0 until items.length()) {
                    val c = items.getJSONObject(j)
                    val name = c.getString("name")
                    val value = c.getString("value")
                    val domain = if (c.isNull("domain")) null else c.optString("domain")
                    // 只接受 muse.ai 域，防无关来源
                    if (domain != null && !domain.endsWith("muse.ai")) continue
                    val url = c.optString("source_url", "https://muse.ai/")
                    if (!url.startsWith("https://") || !url.contains("muse.ai")) continue
                    val sb = StringBuilder()
                    sb.append(name).append('=').append(value)
                    if (domain != null) sb.append("; Domain=").append(domain)
                    val path = if (c.isNull("path")) "/" else c.optString("path", "/")
                    sb.append("; Path=").append(path)
                    if (!c.isNull("expires_at_unix_seconds")) {
                        val exp = c.getLong("expires_at_unix_seconds") * 1000
                        val fmt = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US)
                        fmt.timeZone = TimeZone.getTimeZone("GMT")
                        sb.append("; Expires=").append(fmt.format(Date(exp)))
                    }
                    if (c.optBoolean("secure", true)) sb.append("; Secure")
                    if (!c.isNull("http_only") && c.getBoolean("http_only")) sb.append("; HttpOnly")
                    if (!c.isNull("same_site")) {
                        when (c.getString("same_site")) {
                            "lax" -> sb.append("; SameSite=Lax")
                            "strict" -> sb.append("; SameSite=Strict")
                            "none" -> sb.append("; SameSite=None")
                        }
                    }
                    cm.setCookie(url, sb.toString())
                    written++
                }
            }
            cm.flush()
            Log.i(TAG, "account import written cookies=" + written)
            WebCapsule.get(this).reload()
            toast("导入完成（" + written + " 条），官网胶囊同步中")
        } catch (e: Exception) {
            Log.w(TAG, "import write failed: " + e.javaClass.simpleName)
            toast("写入失败")
        }
        finish()
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    companion object {
        private const val TAG = "NailongImport"
        private const val REQ_PICK = 7
        private val AAD = "muse-account-transfer:v1:PBKDF2-HMAC-SHA256:600000:AES-256-GCM"
                .toByteArray(StandardCharsets.US_ASCII)
        // 防未用警告占位（MessageDigest 供后续校验扩展）
        @Suppress("unused") private val digestName = MessageDigest::class.java.name
    }
}
