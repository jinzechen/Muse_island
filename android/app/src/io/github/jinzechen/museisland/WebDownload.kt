package io.github.jinzechen.museisland

import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.webkit.CookieManager
import android.webkit.URLUtil
import android.webkit.WebView
import android.widget.Toast
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * 网页下载真落手机 Download（2026-12-22 用户反馈：网页端下载弹下载失败）。
 *
 * 病根（v38）：blob/data 走 saveBase64 直写公共 Download 目录
 * （Environment.getExternalStoragePublicDirectory + File.writeBytes）。
 * targetSdk 34 分区存储下普通 App 没 WRITE_EXTERNAL_STORAGE（清单里
 * 也没声明），直写必 EACCES——这就是「下载存失败」。学 Android 官方
 * MediaStore.Downloads 集合（API 29+，写自家下载不要存储权限）+
 * 开源 saveToDownloads 的 IS_PENDING 原子写：先 IS_PENDING=1 占位、
 * 流式写、再 IS_PENDING=0 发布，半截文件不露面。
 *
 * blob 大文件旧路整包 base64 一根字符串过桥，内存和桥都吃不消；
 * 改页面按 768KB 切片、逐片 FileReader 转 base64 顺序过桥，落
 * cacheDir 临时文件，齐了再整份搬进 MediaStore。普通 http(s) 链接
 * 仍走系统 DownloadManager（带 cookie/UA，后台可靠），但补完成
 * 回执：成功/失败都明说，失败带系统 reason 码，不再只弹一句
 * 「正在下载」就没下文。DownloadManager 起不来时退自家流式抓取
 * （带同一套 cookie/UA）进 MediaStore，不让用户白点。
 *
 * HIG feedback.md：任务成败要明说、失败要说清为什么；下载是
 * 非打断反馈，用 toast + 系统通知，不弹模态框挡对话。
 */
/** 下载同步:长按页与网页面同一条下载链,状态两边都报。 */
object DownloadSync {
    private val listeners = java.util.concurrent.CopyOnWriteArrayList<(String) -> Unit>()
    fun addListener(l: (String) -> Unit) { if (!listeners.contains(l)) listeners.add(l) }
    fun emit(msg: String) {
        Handler(Looper.getMainLooper()).post {
            listeners.forEach { try { it(msg) } catch (e: Exception) {} }
        }
    }
}

object WebDownload {
    // s232:点网页卡兜底时页面触发的下载用期望真名落盘,不用猜名
    @Volatile private var expectedName = ""
    @Volatile private var expectedAt = 0L
    fun expectName(name: String) {
        expectedName = sanitize(name); expectedAt = System.currentTimeMillis()
    }
    /** s232:正文在手直接落 Download(真名),复用 MediaStore 原子发布。 */
    fun saveBytes(ctx: Context, name: String, bytes: ByteArray, mime: String) {
        if (bytes.isEmpty()) { toast(ctx, "下载失败，没拿到文件内容"); return }
        Thread {
            try {
                val dir = File(ctx.cacheDir, "web-download").apply { mkdirs() }
                val tmp = File(dir, System.currentTimeMillis().toString() + ".part")
                tmp.writeBytes(bytes)
                publish(ctx, tmp, sanitize(name), mime)
            } catch (e: Exception) {
                RunLog.w("下载", "正文落盘失败:" + e.message)
                toast(ctx, "下载存失败：" + e.message)
            }
        }.start()
    }
    private const val BRIDGE = "IslandDownload"
    private val main = Handler(Looper.getMainLooper())
    private val pending = HashMap<Long, String>()
    @Volatile private var receiverOn = false

    /** blob 分片桥。页面 JS 顺序调用：begin → chunk* → end / fail。 */
    class Bridge(private val ctx: Context) {
        private var tmp: File? = null
        private var out: FileOutputStream? = null
        private var name = ""
        private var mime = ""

        @android.webkit.JavascriptInterface
        @Synchronized fun begin(n: String, m: String) {
            closeQuiet()
            name = sanitize(n); mime = m
            try {
                val dir = File(ctx.cacheDir, "web-download").apply { mkdirs() }
                tmp = File(dir, System.currentTimeMillis().toString() + ".part")
                out = FileOutputStream(tmp)
            } catch (e: Exception) {
                RunLog.w("下载", "临时文件建不起来:" + e.message)
                toast(ctx, "下载失败，临时文件建不起来：" + e.message)
            }
        }

        @android.webkit.JavascriptInterface
        @Synchronized fun chunk(b64: String) {
            try { out?.write(android.util.Base64.decode(b64, android.util.Base64.DEFAULT)) }
            catch (e: Exception) { RunLog.w("下载", "分片写失败:" + e.message) }
        }

        @android.webkit.JavascriptInterface
        @Synchronized fun end() {
            val f = tmp; val n = name; val m = mime
            closeQuiet(); tmp = null
            if (f == null || !f.exists() || f.length() == 0L) {
                toast(ctx, "下载失败，没拿到文件内容"); f?.delete(); return
            }
            publish(ctx, f, n, m)
        }

        @android.webkit.JavascriptInterface
        @Synchronized fun fail(why: String) {
            val f = tmp; closeQuiet(); tmp = null; f?.delete()
            RunLog.w("下载", "页面取 blob 失败:" + why.take(200))
            toast(ctx, "下载失败，页面没取到文件：" + why.take(80))
        }

        private fun closeQuiet() {
            try { out?.close() } catch (ignored: Exception) {}
            out = null
        }
    }

    fun install(ctx: Context, wv: WebView, @Suppress("UNUSED_PARAMETER") legacyBridge: String = "") {
        // 自家桥名独立，不跟常驻页的 IslandBridge 抢；登录页的
        // WebView 以前压根没装下载监听，点了什么都不发生，一并补上。
        try { wv.addJavascriptInterface(Bridge(ctx.applicationContext), BRIDGE) }
        catch (ignored: Exception) {}
        installReceiver(ctx)
        wv.setDownloadListener { url, ua, cd, mime, _ ->
            handle(ctx, wv, url, ua, sanitize(URLUtil.guessFileName(url, cd, mime)), mime)
        }
    }

    /** s144 长按页文件卡点按：与网页点下载同一条通道，不另造。 */
    fun download(ctx: Context, wv: WebView, url: String, name: String) {
        handle(ctx, wv, url, wv.settings.userAgentString,
            sanitize(name.ifBlank { URLUtil.guessFileName(url, null, null) }), null)
    }

    private fun handle(ctx: Context, wv: WebView, url: String, ua: String?,
                       rawName: String, mime: String?) {
            val name = if (expectedName.isNotBlank() &&
                System.currentTimeMillis() - expectedAt < 20000) {
                val n = expectedName; expectedName = ""; n } else rawName
            RunLog.i("下载", "点下载 name=" + name + " mime=" + mime +
                " scheme=" + url.substringBefore(':'))
            if (url.startsWith("blob:") || url.startsWith("data:")) {
                // 切片顺序过桥：每片 768KB 原始字节，base64 约 1MB，
                // 桥和内存都稳。任一片出错走 fail，明说不装成功。
                val js = "(async()=>{try{const r=await fetch(" + jsStr(url) + ");" +
                    "if(!r.ok)throw new Error('HTTP '+r.status);" +
                    "const b=await r.blob();const B=window." + BRIDGE + ";" +
                    "B.begin(" + jsStr(name) + "," + jsStr(mime ?: "") + ");" +
                    "const CH=768*1024;" +
                    "for(let i=0;i<b.size;i+=CH){const s=b.slice(i,i+CH);" +
                    "const buf=await s.arrayBuffer();const u=new Uint8Array(buf);" +
                    "let bin='';for(let j=0;j<u.length;j+=32768)" +
                    "bin+=String.fromCharCode.apply(null,u.subarray(j,j+32768));" +
                    "B.chunk(btoa(bin));}" +
                    "B.end();}catch(e){try{window." + BRIDGE +
                    ".fail(String(e&&e.message||e));}catch(_){}}})()"
                wv.evaluateJavascript(js, null)
                toast(ctx, "正在下载 " + name + " …")
            } else if (url.startsWith("http://") || url.startsWith("https://")) {
                enqueueSystem(ctx, url, ua, name, mime)
            } else {
                RunLog.w("下载", "不认的下载地址 scheme=" + url.substringBefore(':'))
                toast(ctx, "这个下载链接我不认（" + url.substringBefore(':') + "），没下成")
            }
    }

    private fun enqueueSystem(ctx: Context, url: String, ua: String?,
                              name: String, mime: String?) {
        try {
            val req = DownloadManager.Request(Uri.parse(url))
            if (!mime.isNullOrBlank()) req.setMimeType(mime)
            CookieManager.getInstance().getCookie(url)?.let { req.addRequestHeader("Cookie", it) }
            if (!ua.isNullOrBlank()) req.addRequestHeader("User-Agent", ua)
            req.setTitle(name); req.setDescription("下载到 Download 文件夹")
            req.setNotificationVisibility(
                DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            req.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name)
            req.setAllowedOverMetered(true); req.setAllowedOverRoaming(true)
            val dm = ctx.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            val id = dm.enqueue(req)
            synchronized(pending) { pending[id] = name }
            RunLog.i("下载", "系统下载已排队 id=" + id + " name=" + name)
            toast(ctx, "正在下载 " + name + "，完事在 Download 文件夹"); DownloadSync.emit("正在下载「" + name + "」，完事落 Download 文件夹，长按页和网页同步。")
        } catch (e: Exception) {
            // 系统下载起不来别直接认输：自家带 cookie 流式抓一份
            RunLog.w("下载", "系统下载没起成(" + e.message + ")，改自家抓取")
            fetchOurselves(ctx, url, ua, name, mime)
        }
    }

    private fun fetchOurselves(ctx: Context, url: String, ua: String?,
                               name: String, mime: String?) {
        toast(ctx, "正在下载 " + name + " …")
        Thread {
            var conn: HttpURLConnection? = null
            try {
                val dir = File(ctx.cacheDir, "web-download").apply { mkdirs() }
                val tmp = File(dir, System.currentTimeMillis().toString() + ".part")
                var cur = url; var hops = 0
                while (true) {
                    conn = (URL(cur).openConnection() as HttpURLConnection).apply {
                        instanceFollowRedirects = false
                        connectTimeout = 15000; readTimeout = 60000
                        CookieManager.getInstance().getCookie(cur)?.let {
                            setRequestProperty("Cookie", it) }
                        if (!ua.isNullOrBlank()) setRequestProperty("User-Agent", ua)
                    }
                    val code = conn.responseCode
                    if (code in 301..308 && code != 304) {
                        val loc = conn.getHeaderField("Location")
                        conn.disconnect()
                        if (loc.isNullOrBlank() || ++hops > 8)
                            throw java.io.IOException("跳转太多或没地址 HTTP " + code)
                        cur = URL(URL(cur), loc).toString(); continue
                    }
                    if (code !in 200..299) throw java.io.IOException("HTTP " + code)
                    conn.inputStream.use { input ->
                        FileOutputStream(tmp).use { input.copyTo(it, 64 * 1024) }
                    }
                    break
                }
                if (tmp.length() == 0L) { tmp.delete(); throw java.io.IOException("文件是空的") }
                publish(ctx, tmp, name, mime ?: conn?.contentType ?: "")
            } catch (e: Exception) {
                RunLog.w("下载", "自家抓取失败:" + e.message)
                main.post { toast(ctx, "下载失败：" + e.message) }
            } finally { try { conn?.disconnect() } catch (ignored: Exception) {} }
        }.start()
    }

    /** 临时文件搬进公共 Download：API29+ MediaStore，旧系统直写兜底。 */
    private fun publish(ctx: Context, tmp: File, name: String, mime: String) {
        Thread {
            try {
                val shown = if (Build.VERSION.SDK_INT >= 29)
                    publishMediaStore(ctx, tmp, name, mime)
                else publishLegacy(tmp, name)
                RunLog.i("下载", "已存 Download/" + shown + " " + tmp.length() + "B")
                main.post { toast(ctx, "下载好了：" + shown + "（Download 文件夹）") }; DownloadSync.emit("下载好了：「" + shown + "」已落 Download 文件夹。")
            } catch (e: Exception) {
                // MediaStore 也失败时至少留一份在 App 专属目录，明说位置
                try {
                    val dir = ctx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
                    if (dir != null) {
                        dir.mkdirs(); val f = uniqueFile(dir, name)
                        tmp.copyTo(f, overwrite = true)
                        RunLog.w("下载", "公共 Download 存不进(" + e.message +
                            ")，存 App 目录 " + f.absolutePath)
                        main.post { toast(ctx, "下载好了但公共 Download 存不进，存在 App 目录：" + f.name) }
                    } else throw e
                } catch (e2: Exception) {
                    RunLog.w("下载", "存文件失败:" + e2.message)
                    main.post { toast(ctx, "下载存失败：" + e2.message) }
                }
            } finally { tmp.delete() }
        }.start()
    }

    private fun publishMediaStore(ctx: Context, tmp: File, name: String, mime: String): String {
        val resolver = ctx.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            if (mime.isNotBlank()) put(MediaStore.Downloads.MIME_TYPE, mime.substringBefore(';').trim())
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw java.io.IOException("MediaStore 不给建文件")
        try {
            resolver.openOutputStream(uri)?.use { out ->
                tmp.inputStream().use { it.copyTo(out, 64 * 1024) }
            } ?: throw java.io.IOException("MediaStore 打不开写入")
            val done = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
            resolver.update(uri, done, null, null)
        } catch (e: Exception) {
            try { resolver.delete(uri, null, null) } catch (ignored: Exception) {}
            throw e
        }
        // 同名时系统会自动改名，读回真名再报，不报假名
        var shown = name
        try {
            resolver.query(uri, arrayOf(MediaStore.Downloads.DISPLAY_NAME),
                null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0)?.let { shown = it }
            }
        } catch (ignored: Exception) {}
        return shown
    }

    @Suppress("DEPRECATION")
    private fun publishLegacy(tmp: File, name: String): String {
        val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        dir.mkdirs()
        val f = uniqueFile(dir, name)
        tmp.copyTo(f, overwrite = true)
        return f.name
    }

    private fun uniqueFile(dir: File, name: String): File {
        var f = File(dir, name)
        if (!f.exists()) return f
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var i = 1
        while (f.exists()) { f = File(dir, base + " (" + i + ")" + ext); i++ }
        return f
    }

    private fun installReceiver(ctx: Context) {
        if (receiverOn) return
        receiverOn = true
        val app = ctx.applicationContext
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                val id = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1L)
                val name = synchronized(pending) { pending.remove(id) } ?: return
                try {
                    val dm = c.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
                    dm.query(DownloadManager.Query().setFilterById(id))?.use { cur ->
                        if (cur.moveToFirst()) {
                            val status = cur.getInt(cur.getColumnIndexOrThrow(
                                DownloadManager.COLUMN_STATUS))
                            if (status == DownloadManager.STATUS_SUCCESSFUL) {
                                val bytes = try { cur.getLong(cur.getColumnIndexOrThrow(
                                    DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)) } catch (e: Exception) { -1L }
                                val local = try { cur.getString(cur.getColumnIndexOrThrow(
                                    DownloadManager.COLUMN_LOCAL_URI)) } catch (e: Exception) { "" }
                                RunLog.i("下载", "系统下载完成 " + name + " 字节=" + bytes +
                                    " 落点=" + local + " (系统DownloadManager,非aria2)")
                                toast(c, "下载好了：" + name + "（Download 文件夹）"); DownloadSync.emit("下载好了：「" + name + "」已落 Download 文件夹。")
                            } else {
                                val reason = cur.getInt(cur.getColumnIndexOrThrow(
                                    DownloadManager.COLUMN_REASON))
                                RunLog.w("下载", "系统下载失败 " + name +
                                    " status=" + status + " reason=" + reason)
                                toast(c, "下载失败：" + name + "（系统原因码 " + reason + "）"); DownloadSync.emit("下载失败：「" + name + "」（系统原因码 " + reason + "）。")
                            }
                        }
                    }
                } catch (e: Exception) {
                    RunLog.w("下载", "下载回执读不出来:" + e.message)
                }
            }
        }
        try {
            val filter = IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE)
            if (Build.VERSION.SDK_INT >= 33)
                app.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            else @Suppress("UnspecifiedRegisterReceiverFlag") app.registerReceiver(receiver, filter)
        } catch (e: Exception) {
            receiverOn = false
            RunLog.w("下载", "完成回执挂不上:" + e.message)
        }
    }

    /** 旧桥兼容：整包 base64 也走同一条 MediaStore 发布路。 */
    fun saveBase64(ctx: Context, name: String, mime: String, b64: String) {
        if (name.isBlank() || b64.isBlank()) { toast(ctx, "下载失败，没拿到文件"); return }
        Thread {
            try {
                val dir = File(ctx.cacheDir, "web-download").apply { mkdirs() }
                val tmp = File(dir, System.currentTimeMillis().toString() + ".part")
                tmp.writeBytes(android.util.Base64.decode(b64, android.util.Base64.DEFAULT))
                publish(ctx, tmp, sanitize(name), mime)
            } catch (e: Exception) {
                RunLog.w("下载", "存文件失败:" + e.message)
                main.post { toast(ctx, "下载存失败：" + e.message) }
            }
        }.start()
    }

    fun sanitize(n: String): String {
        val clean = n.substringAfterLast('/').substringAfterLast('\\')
            .replace(Regex("[\\u0000-\\u001f]"), "_").trim()
        return if (clean.isBlank() || clean == "." || clean == "..")
            "download-" + System.currentTimeMillis() else clean
    }

    private fun jsStr(s: String) = "'" + s.replace("\\", "\\\\")
        .replace("'", "\\'").replace("\n", "\\n").replace("\r", "\\r") + "'"

    private fun toast(ctx: Context, t: String) {
        main.post {
            try { Toast.makeText(ctx, t, Toast.LENGTH_LONG).show() }
            catch (ignored: Exception) {}
        }
    }
}
