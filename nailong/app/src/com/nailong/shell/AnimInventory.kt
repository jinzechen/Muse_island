package com.nailong.shell

import android.content.Context
import android.util.Base64
import android.util.Log
import android.webkit.JavascriptInterface
import android.webkit.WebView
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File
import java.security.MessageDigest

/**
 * 动画素材本地盘点（2026-12-21 用户授权：「你抓包我本地的」，并纠正不搬服务器）。
 *
 * 边界写死在实现里：
 * - 登录态一步不挪窝：这里不读 CookieManager、不导出会话、不碰 WebView 存储。
 *   素材下载由页面自己 fetch（和页面正常加载同一条路），完整地址不出页面，
 *   Kotlin 只收到脱敏路径、类型和素材字节。
 * - 素材和清单只存应用私有目录 files/avatar-cache/，不往服务器传任何东西。
 * - 通话中只记一次元素元数据（判嘴型是文件还是媒体流），不下载、不扫资源表。
 *
 * 触发：装机后页面第一次健康就自动跑；之后状态类别或形象资源变了再跑，
 * 同一个键不重复。清单追加到 inventory.jsonl，素材按内容哈希落盘 assets/，
 * 每件素材的格式嗅探、大小、原始尺寸记 assets.jsonl。
 */
object AnimInventory {
    private const val TAG = "NailongAnimInv"
    private val seenKeys = HashSet<String>()
    @Volatile private var callDone = false
    @Volatile private var running = false

    private fun dir(ctx: Context): File =
        File(ctx.filesDir, "avatar-cache").apply { mkdirs() }

    /** 状态词无限、动作有限：先归类，原始状态词照样记进清单。 */
    private fun category(status: String): String = when {
        status.isEmpty() -> "unknown"
        status.contains("空闲") -> "idle"
        status.contains("听") -> "listen"
        status.contains("思考") || status.contains("分析中") -> "think"
        status.contains("正在回复") || status.contains("说话") -> "speak"
        else -> "work"
    }

    fun observe(ctx: Context, wv: WebView, status: String, inCall: Boolean,
                avTag: String, avSrcPat: String) {
        if (running) return
        if (inCall) {
            if (callDone) return
            callDone = true
            run(ctx, wv, "call", status, true)
            return
        }
        callDone = false
        if (status.isEmpty()) return
        val key = category(status) + "|" + avTag + "|" + avSrcPat
        synchronized(seenKeys) { if (!seenKeys.add(key)) return }
        run(ctx, wv, category(status), status, false)
    }

    private fun run(ctx: Context, wv: WebView, cat: String, status: String, inCall: Boolean) {
        running = true
        val js = JS.replace("__CAT__", cat).replace("__CALL__", if (inCall) "1" else "0")
        try {
            wv.evaluateJavascript(js) { value ->
                running = false
                try {
                    if (value == null || value == "null") return@evaluateJavascript
                    val json = JSONTokener(value).nextValue().toString()
                    val o = JSONObject(json)
                    o.put("category", cat); o.put("status", status)
                    o.put("inCall", inCall); o.put("atMs", System.currentTimeMillis())
                    Thread {
                        try {
                            File(dir(ctx), "inventory.jsonl")
                                .appendText(o.toString() + "\n")
                            val els = o.optJSONArray("elements")?.length() ?: 0
                            val res = o.optJSONArray("resources")?.length() ?: 0
                            Log.i(TAG, "inventory cat=$cat status=\"$status\" elements=$els " +
                                    "resources=$res runtimes=" + o.optJSONArray("runtimes"))
                        } catch (e: Exception) { Log.w(TAG, "inventory write", e) }
                    }.start()
                } catch (e: Exception) { Log.w(TAG, "inventory parse", e) }
            }
        } catch (e: Exception) { running = false; Log.w(TAG, "inventory run", e) }
    }

    /** 页面 fetch 回来的素材。meta 只有脱敏路径和类型，没有完整地址。 */
    class Bridge(private val ctx: Context) {
        @JavascriptInterface
        fun asset(metaJson: String, b64: String) {
            Thread {
                try {
                    val m = JSONObject(metaJson)
                    val bytes = Base64.decode(b64, Base64.DEFAULT)
                    val sha = MessageDigest.getInstance("SHA-256").digest(bytes)
                        .joinToString("") { "%02x".format(it) }
                    val info = sniff(bytes, m.optString("type"))
                    val ext = info.optString("ext", "bin")
                    val assets = File(dir(ctx), "assets").apply { mkdirs() }
                    val f = File(assets, sha.take(16) + "." + ext)
                    val fresh = !f.exists()
                    if (fresh) f.writeBytes(bytes)
                    info.put("sha16", sha.take(16)); info.put("bytes", bytes.size)
                    info.put("pat", m.optString("pat")); info.put("type", m.optString("type"))
                    info.put("category", m.optString("category"))
                    info.put("from", m.optString("from"))
                    info.put("atMs", System.currentTimeMillis())
                    File(dir(ctx), "assets.jsonl").appendText(info.toString() + "\n")
                    Log.i(TAG, "asset " + (if (fresh) "saved " else "dup ") + info)
                } catch (e: Exception) { Log.w(TAG, "asset", e) }
            }.start()
        }
    }

    /** 格式嗅探加原始尺寸。矢量还是位图、48dp(156px)够不够清，靠这几个数定。 */
    private fun sniff(b: ByteArray, type: String): JSONObject {
        val o = JSONObject()
        fun s(i: Int, n: Int) = if (b.size >= i + n) String(b, i, n, Charsets.US_ASCII) else ""
        fun u(i: Int) = if (i < b.size) b[i].toInt() and 0xFF else 0
        val head = if (b.size > 0) String(b, 0, minOf(b.size, 4096), Charsets.UTF_8) else ""
        when {
            s(0, 4) == "RIFF" && s(8, 4) == "WEBP" -> {
                o.put("format", "webp"); o.put("ext", "webp"); o.put("vector", false)
                o.put("animated", head.contains("ANIM") || s(12, 4) == "VP8X" && (u(20) and 2) != 0)
                bounds(b, o)
            }
            s(0, 3) == "GIF" -> { o.put("format", "gif"); o.put("ext", "gif")
                o.put("vector", false); o.put("animated", true); bounds(b, o) }
            u(0) == 0x89 && s(1, 3) == "PNG" -> { o.put("format", "png"); o.put("ext", "png")
                o.put("vector", false); o.put("animated", head.contains("acTL")); bounds(b, o) }
            u(0) == 0xFF && u(1) == 0xD8 -> { o.put("format", "jpeg"); o.put("ext", "jpg")
                o.put("vector", false); bounds(b, o) }
            s(4, 4) == "ftyp" -> { o.put("format", "mp4"); o.put("ext", "mp4")
                o.put("vector", false); o.put("animated", true); videoInfo(b, o) }
            u(0) == 0x1A && u(1) == 0x45 && u(2) == 0xDF && u(3) == 0xA3 -> {
                o.put("format", "webm"); o.put("ext", "webm"); o.put("vector", false)
                o.put("animated", true); videoInfo(b, o) }
            s(0, 4) == "RIVE" -> { o.put("format", "rive"); o.put("ext", "riv")
                o.put("vector", true); o.put("animated", true) }
            u(0) == 0x50 && u(1) == 0x4B -> { o.put("format", "zip(dotLottie?)")
                o.put("ext", "lottie"); o.put("vector", true); o.put("animated", true) }
            head.trimStart().startsWith("{") -> {
                try {
                    val j = JSONObject(String(b, Charsets.UTF_8))
                    if (j.has("layers") && (j.has("fr") || j.has("v"))) {
                        o.put("format", "lottie"); o.put("ext", "json"); o.put("vector", true)
                        o.put("animated", true); o.put("w", j.optInt("w")); o.put("h", j.optInt("h"))
                        o.put("fr", j.optDouble("fr")); o.put("ip", j.optDouble("ip"))
                        o.put("op", j.optDouble("op"))
                        o.put("assets", j.optJSONArray("assets")?.length() ?: 0) // 内嵌位图层数
                    } else { o.put("format", "json"); o.put("ext", "json") }
                } catch (e: Exception) { o.put("format", "json?"); o.put("ext", "json") }
            }
            head.contains("<svg") -> {
                o.put("format", "svg"); o.put("ext", "svg"); o.put("vector", true)
                o.put("animated", head.contains("<animate") || head.contains("@keyframes"))
                Regex("viewBox=\"([^\"]+)\"").find(head)?.let { o.put("viewBox", it.groupValues[1]) }
            }
            else -> { o.put("format", "unknown:" + type); o.put("ext", "bin") }
        }
        val w = o.optInt("w", 0)
        if (w > 0 && !o.optBoolean("vector")) o.put("enoughFor156px", w >= 156)
        return o
    }

    private fun bounds(b: ByteArray, o: JSONObject) {
        try {
            val opt = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeByteArray(b, 0, b.size, opt)
            o.put("w", opt.outWidth); o.put("h", opt.outHeight)
        } catch (ignored: Exception) {}
    }

    private fun videoInfo(b: ByteArray, o: JSONObject) {
        var tmp: File? = null
        try {
            tmp = File.createTempFile("nl-anim", ".bin"); tmp.writeBytes(b)
            val r = android.media.MediaMetadataRetriever()
            r.setDataSource(tmp.absolutePath)
            fun m(k: Int) = r.extractMetadata(k)?.toLongOrNull() ?: 0L
            o.put("w", m(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH))
            o.put("h", m(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT))
            o.put("durationMs", m(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION))
            o.put("hasAudio", r.extractMetadata(
                android.media.MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) ?: "")
            r.release()
        } catch (ignored: Exception) {} finally { tmp?.delete() }
    }

    // 照 动画素材/盘点脚本-只读.js（Playwright response 监听 + Resource Timing 模型），
    // 补两件事：canvas 背后是什么上下文、素材由页面自己 fetch 回私有目录。
    private const val JS = """
(function(){
 var CAT='__CAT__', CALL=__CALL__;
 var pat=function(u){try{var x=new URL(u,location.href);
  return x.host+x.pathname.replace(/[/][0-9a-fA-F-]{16,}/g,'/:id').replace(/[/][0-9]+/g,'/:n');}
  catch(e){return String(u||'').slice(0,24);}};
 var kind=function(p){p=p.toLowerCase();
  if(/\.lottie/.test(p))return 'dotLottie?'; if(/\.riv/.test(p))return 'Rive?';
  if(/\.webm/.test(p))return 'video-webm'; if(/\.mp4/.test(p))return 'video-mp4';
  if(/\.webp/.test(p))return 'webp'; if(/\.gif/.test(p))return 'gif';
  if(/\.svg/.test(p))return 'svg'; if(/\.png/.test(p))return 'png';
  if(/\.jpe?g/.test(p))return 'jpeg'; if(/\.json/.test(p))return 'json';
  if(/^blob:/.test(p))return 'blob'; if(/^data:/.test(p))return 'data'; return 'other';};
 var els=[], cands={};
 document.querySelectorAll('img,canvas,svg,video').forEach(function(e){
  var r=e.getBoundingClientRect(); if(r.width<24||r.height<24)return;
  var src=e.currentSrc||e.src||'';
  var o={tag:e.tagName,
   rect:[Math.round(r.left),Math.round(r.top),Math.round(r.width),Math.round(r.height)],
   natural:[e.naturalWidth||e.videoWidth||e.width||0,e.naturalHeight||e.videoHeight||e.height||0],
   pat:src?pat(src):'', kind:src?kind(pat(src)):'',
   srcObject:!!e.srcObject, paused:!!e.paused,
   currentTime:e.currentTime?+e.currentTime.toFixed(2):null,
   duration:(e.duration&&isFinite(e.duration))?+e.duration.toFixed(2):null,
   loop:!!e.loop, readyState:e.readyState||0,
   cls:String(e.className&&e.className.baseVal!==undefined?e.className.baseVal:e.className||'').slice(0,160)};
  try{var cs=getComputedStyle(e);o.blend=cs.mixBlendMode;o.filter=cs.filter;o.opacity=cs.opacity;
   o.bg=cs.backgroundColor;}catch(x){}
  if(e.tagName==='CANVAS'){try{o.ctx=e.getContext('2d')?'2d':
    ((e.getContext('webgl2')||e.getContext('webgl'))?'webgl':'none');}catch(x){o.ctx='err';}
   o.dataKeys=Object.keys(e.dataset||{});}
  if(e.tagName==='SVG'){o.children=e.children.length;
   o.animateTags=e.querySelectorAll('animate,animateTransform,animateMotion').length;}
  els.push(o);
  if(src&&!/^data:/.test(src))cands[src]={pat:pat(src),from:'element:'+e.tagName};});
 var res=[];
 if(!CALL){try{performance.getEntriesByType('resource').forEach(function(e){
   var p=pat(e.name), k=kind(p);
   if(k==='other'&&!/img|fetch|xmlhttprequest/.test(e.initiatorType))return;
   res.push({kind:k,type:e.initiatorType,
     size:e.transferSize||e.encodedBodySize||e.decodedBodySize||0,pat:p});
   if(/lottie|Rive|video|webp|gif|svg/.test(k)&&!cands[e.name])
     cands[e.name]={pat:p,from:'resource'};});}catch(e){}}
 var runtimes=['lottie','bodymovin','rive','Rive','DotLottie','dotLottie']
   .filter(function(k){return !!window[k];});
 if(!CALL&&window.NailongAnim){
  window.__nlInvDone=window.__nlInvDone||{};
  Object.keys(cands).forEach(function(u){
   if(window.__nlInvDone[u])return; window.__nlInvDone[u]=1;
   var meta=cands[u];
   fetch(u).then(function(r){ if(!r.ok)throw 0;
     var t=r.headers.get('content-type')||'';
     return r.arrayBuffer().then(function(ab){return {t:t,ab:ab};});})
   .then(function(x){ if(x.ab.byteLength>12*1024*1024)return;
     var b=new Uint8Array(x.ab), s='';
     for(var i=0;i<b.length;i+=32768)
       s+=String.fromCharCode.apply(null,b.subarray(i,i+32768));
     window.NailongAnim.asset(JSON.stringify(
       {pat:meta.pat,from:meta.from,type:x.t,category:CAT}), btoa(s));})
   .catch(function(){});});}
 return JSON.stringify({at:new Date().toISOString(),runtimes:runtimes,
   theme:{htmlCls:String(document.documentElement.className).slice(0,120),
    dark:!!(window.matchMedia&&matchMedia('(prefers-color-scheme: dark)').matches),
    bodyBg:document.body?getComputedStyle(document.body).backgroundColor:''},
   dpr:devicePixelRatio||1,elements:els,resources:res,
   candidates:Object.keys(cands).length});
})()
"""
}
