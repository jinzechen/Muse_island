package com.nailong.shell

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets

/**
 * 奶龙App对话 <-> Muse 映射：用户说的话同步到服务器邮箱，
 * Muse回复下发后在岛/会话显示并朗读。没等到回复先本地兜底，
 * 回复到达后由下一次轮询补播（只在唤醒状态说话）。
 */
class ChatSync private constructor() {
    interface Cb {
        fun onReply(text: String)
        fun onTimeout()
    }

    interface Push {
        fun onReply(text: String)
        fun onStatus(text: String)
    }

    companion object {
        private const val TAG = "NailongChat"

        @Volatile
        private var pollerStarted = false

        /** 常驻轮询：迟到回复也补收（旧版只等25秒，Muse回复常>25秒全被丢）。 */
        @JvmStatic
        @Synchronized
        fun startPoller(ctx: Context, push: Push) {
            if (pollerStarted) return
            pollerStarted = true
            val app = ctx.applicationContext
            Thread({
                val sp: SharedPreferences =
                    app.getSharedPreferences("chat", Context.MODE_PRIVATE)
                try { // 首次以当前最大id为基线，不补播历史旧回复
                    if (!sp.getBoolean("pollerInit", false)) {
                        val p0 = post(
                            app,
                            JSONObject().put("action", "poll").put("after", 0)
                        )
                        val m0 = p0.optJSONArray("msgs")
                        var mx = sp.getLong("lastId", 0)
                        if (m0 != null) for (i in 0 until m0.length())
                            mx = Math.max(mx, m0.getJSONObject(i).optLong("id"))
                        sp.edit().putLong("lastId", mx).putBoolean("pollerInit", true).apply()
                        Log.i(TAG, "poller baseline lastId=" + mx)
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "poller baseline failed: " + e.message)
                }
                while (true) {
                    try {
                        val after = sp.getLong("lastId", 0)
                        val p = post(
                            app,
                            JSONObject().put("action", "poll").put("after", after).put("wait", 25)
                        )
                        val msgs = p.optJSONArray("msgs")
                        if (msgs != null) for (i in 0 until msgs.length()) {
                            val m = msgs.getJSONObject(i)
                            sp.edit().putLong("lastId", m.optLong("id")).apply()
                            // 邮箱只留播报通道：状态/对话走内置网页壳直连官网，
                            // 不再绕邮箱同步（23:14 用户定）。非播报一律忽略。
                            val txt = m.optString("text")
                            if ("muse" == m.optString("role") && txt.startsWith("每分钟播报")) {
                                Log.i(TAG, "push broadcast id=" + m.optLong("id"))
                                push.onReply(txt)
                            }
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "poller: " + e.message)
                        try {
                            Thread.sleep(2000)
                        } catch (ignored: Exception) {
                        }
                    }
                }
            }, "nailong-poller").start()
        }

        @JvmStatic
        fun sendOnly(ctx: Context, heard: String?, cb: Cb) {
            // 对话走官网通话，不再把用户话发邮箱
            Log.i(TAG, "sendOnly disabled (web shell direct)")
            return
        }

        private fun post(ctx: Context, req: JSONObject): JSONObject {
            val url: String
            val token: String
            ctx.assets.open("upload.json").use { input ->
                val b = ByteArray(input.available())
                val n = input.read(b)
                val o = JSONObject(String(b, 0, n, StandardCharsets.UTF_8))
                url = o.getString("url").replace("nailong-upload", "nailong-chat")
                token = o.getString("token")
            }
            val c = URL(url).openConnection() as HttpURLConnection
            c.requestMethod = "POST"
            c.connectTimeout = 6000
            c.readTimeout = 35000
            c.setRequestProperty("Connection", "keep-alive")
            c.doOutput = true
            c.setRequestProperty("X-Nailong-Token", token)
            c.setRequestProperty("Content-Type", "application/json")
            c.outputStream.use { out ->
                out.write(req.toString().toByteArray(StandardCharsets.UTF_8))
            }
            if (c.responseCode != 200) throw IOException("http " + c.responseCode)
            c.inputStream.use { input ->
                ByteArrayOutputStream().use { bo ->
                    val buf = ByteArray(4096)
                    var n: Int
                    while (input.read(buf).also { n = it } > 0) bo.write(buf, 0, n)
                    return JSONObject(bo.toString("UTF-8"))
                }
            }
        }

    }
}
