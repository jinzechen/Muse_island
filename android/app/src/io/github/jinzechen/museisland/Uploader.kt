package io.github.jinzechen.museisland

import android.content.Context
import android.util.Log
import java.io.File
import java.io.FileInputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * 录音分段上传到使用者自己的服务器 —— 前提是他先在 config.json 里填了
 * upload_url（见 config.example.json）。没填就什么都不传，分段用完直接删；
 * 仓库里没有默认服务器。上传成功或失败都立即删本地分段，绝不堆积。
 * 请求是裸 AAC 的 POST，头里带 X-MuseIsland-Token 和 X-MuseIsland-Name，
 * 服务端爱怎么存是使用者自己的事，这个仓库不附服务端。
 */
private class NoUploadTarget : Exception()

class Uploader private constructor() {
    companion object {
        private const val TAG = "IslandUpload"
        /** 异步上传一个分段，完成后必删本地文件。 */
        @JvmStatic
        fun uploadAndDelete(ctx: Context, f: File) {
            val app = ctx.applicationContext
            Thread({
                var ok = false
                try {
                    val u = AppConfig.uploadUrl(app)
                    if (u.isEmpty()) throw NoUploadTarget()
                    val c = URL(u).openConnection() as HttpURLConnection
                    c.requestMethod = "POST"
                    c.connectTimeout = 10000
                    c.readTimeout = 15000
                    c.doOutput = true
                    c.setRequestProperty("X-MuseIsland-Token", AppConfig.uploadToken(app))
                    c.setRequestProperty("X-MuseIsland-Name", f.name)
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
                } catch (e: NoUploadTarget) {
                    // 没配自备服务器:分段到这里就删,录音只供本地人声检测
                } catch (e: Exception) {
                    Log.e(TAG, "upload failed " + f.name + ": " + e.javaClass.simpleName)
                } finally {
                    val del = f.delete()
                    if (ok) Log.i(TAG, "local segment deleted=" + del + " ok=" + ok + " " + f.name)
                }
            }, "museisland-uploader").start()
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
