package io.github.jinzechen.museisland

import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.webkit.CookieManager
import android.webkit.URLUtil
import android.webkit.WebView
import android.widget.Toast
import java.io.File

/** 网页下载真落手机 Download(用户2026-12-22第5条):普通链接走系统
 * DownloadManager(带cookie/UA),blob/data走页面fetch转base64桥。完有提示。 */
object WebDownload {
    fun install(ctx: Context, wv: WebView, bridgeName: String) {
        wv.setDownloadListener { url, ua, cd, mime, _ ->
            val name = URLUtil.guessFileName(url, cd, mime)
            RunLog.i("下载", "点下载 name=" + name + " mime=" + mime)
            if (url.startsWith("blob:") || url.startsWith("data:")) {
                val js = "(async()=>{try{const r=await fetch(" + jsStr(url) + ");" +
                    "const b=await r.blob();const fr=new FileReader();" +
                    "fr.onload=()=>window." + bridgeName + ".saveDownload(" + jsStr(name) + "," +
                    jsStr(mime ?: "") + ",String(fr.result).split(',')[1]||'');" +
                    "fr.readAsDataURL(b);}catch(e){window." + bridgeName +
                    ".saveDownload('','', '');}})()"
                wv.evaluateJavascript(js, null)
                toast(ctx, "正在下载 " + name + " …")
            } else {
                try {
                    val req = DownloadManager.Request(Uri.parse(url))
                    req.setMimeType(mime)
                    CookieManager.getInstance().getCookie(url)?.let { req.addRequestHeader("Cookie", it) }
                    if (!ua.isNullOrBlank()) req.addRequestHeader("User-Agent", ua)
                    req.setTitle(name); req.setDescription("下载到 Download 文件夹")
                    req.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                    req.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name)
                    (ctx.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager).enqueue(req)
                    toast(ctx, "正在下载 " + name + "，完事在 Download 文件夹")
                } catch (e: Exception) {
                    RunLog.w("下载", "下载没起成:" + e.message); toast(ctx, "下载没起成：" + e.message)
                }
            }
        }
    }
    fun saveBase64(ctx: Context, name: String, b64: String) {
        if (name.isBlank() || b64.isBlank()) { toast(ctx, "下载失败，没拿到文件"); return }
        Thread {
            try {
                val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                dir.mkdirs()
                var f = File(dir, name.replace("/", "_"))
                if (f.exists()) f = File(dir, System.currentTimeMillis().toString() + "-" + f.name)
                f.writeBytes(android.util.Base64.decode(b64, android.util.Base64.DEFAULT))
                RunLog.i("下载", "已存 " + f.absolutePath + " " + f.length() + "B")
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    toast(ctx, "下载好了：" + f.name + "（Download 文件夹）") }
            } catch (e: Exception) {
                RunLog.w("下载", "存文件失败:" + e.message)
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    toast(ctx, "下载存失败：" + e.message) }
            }
        }.start()
    }
    private fun jsStr(s: String) = "'" + s.replace("\\", "\\\\").replace("'", "\\'") + "'"
    private fun toast(ctx: Context, t: String) {
        try { Toast.makeText(ctx, t, Toast.LENGTH_LONG).show() } catch (ignored: Exception) {}
    }
}
