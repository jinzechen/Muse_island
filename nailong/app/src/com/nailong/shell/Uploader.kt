package com.nailong.shell

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets

/**
 * 录音分段直传用户香港服务器（用户要求：不存本地）。
 * 上传成功或失败都立即删本地分段，绝不堆积；失败只记日志。
 * 配置在 assets/upload.json（url+token），不进聊天/报告。
 */
class Uploader private constructor() {
    companion object {
        private const val TAG = "NailongUpload"
        private var url: String? = null
        private var token: String? = null

        @Synchronized
        private fun load(ctx: Context) {
            if (url != null) return
            try {
                ctx.assets.open("upload.json").use { input ->
                    val b = ByteArray(input.available())
                    val n = input.read(b)
                    val o = JSONObject(String(b, 0, n, StandardCharsets.UTF_8))
                    url = o.getString("url")
                    token = o.getString("token")
                }
            } catch (e: Exception) {
                Log.e(TAG, "upload config missing", e)
                url = ""
            }
        }

        /** 异步上传一个分段，完成后必删本地文件。 */
        @JvmStatic
        fun uploadAndDelete(ctx: Context, f: File) {
            val app = ctx.applicationContext
            Thread({
                load(app)
                var ok = false
                try {
                    val u = url
                    if (u.isNullOrEmpty()) throw IOException("no upload url")
                    val c = URL(u).openConnection() as HttpURLConnection
                    c.requestMethod = "POST"
                    c.connectTimeout = 10000
                    c.readTimeout = 15000
                    c.doOutput = true
                    c.setRequestProperty("X-Nailong-Token", token)
                    c.setRequestProperty("X-Nailong-Name", f.name)
                    c.setRequestProperty("Content-Type", "audio/aac")
                    c.outputStream.use { out ->
                        FileInputStream(f).use { input ->
                            val buf = ByteArray(8192)
                            var n: Int
                            while (input.read(buf).also { n = it } > 0) out.write(buf, 0, n)
                        }
                    }
                    val code = c.responseCode
                    ok = code in 200 until 300
                    Log.i(TAG, "upload " + f.name + " bytes=" + f.length() + " http=" + code)
                } catch (e: Exception) {
                    Log.e(TAG, "upload failed " + f.name + ": " + e.message)
                } finally {
                    val del = f.delete()
                    if (ok && NailongRenderer.modeOf(FocusNotif.curState) == NailongRenderer.Mode.GUARD)
                        Log.i(TAG, "local segment deleted=" + del + " ok=" + ok + " " + f.name)
                }
            }, "nailong-uploader").start()
        }

        /** 兜底清理：删除录音目录里超过 maxAgeMs 的分段（按文件名时间戳）。 */
        @JvmStatic
        fun purgeOld(ctx: Context, maxAgeMs: Long, keepName: String?): Int {
            val dir = File(ctx.filesDir, "recordings")
            val files = dir.listFiles() ?: return 0
            val now = System.currentTimeMillis()
            var deleted = 0
            for (f in files) {
                val name = f.name
                if (name == keepName) continue
                var ts = 0L
                try {
                    ts = name.replace(Regex("[^0-9]"), "").toLong()
                } catch (ignored: Exception) {
                }
                val age = if (ts > 0) now - ts else now - f.lastModified()
                if (age > maxAgeMs && f.delete()) {
                    deleted++
                    Log.i(TAG, "purge stale segment " + name + " ageMs=" + age)
                }
            }
            return deleted
        }
    }
}
