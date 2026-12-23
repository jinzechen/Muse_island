package com.nailong.shell.hook

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import java.lang.ref.Reference
import java.lang.reflect.Member
import java.lang.reflect.Method
import java.util.Collections
import java.util.HashSet
import java.util.IdentityHashMap
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

/**
 * 奶龙 LSPosed 入口（只放行 com.nailong.shell，不冒充任何包名）：
 * 1) android(system_server)：HyperOS 长按电源键 launch_voice_assistant 转奶龙会话。
 * 2) SystemUI/插件：焦点通知白名单/鉴权只对奶龙包名放行。
 */
class NailongHook : IXposedHookLoadPackage {
    override fun handleLoadPackage(p: XC_LoadPackage.LoadPackageParam) {
        if ("android" == p.packageName || "system" == p.packageName) hookPower(p.classLoader)
        if ("com.android.systemui" == p.packageName
                || "miui.systemui.plugin" == p.packageName) hookIsland(p.classLoader)
        if ("com.muse.workspace.mobile" == p.packageName) hookMuse(p.classLoader)
    }

    private fun hookPower(cl: ClassLoader) {
        try {
            val type = XposedHelpers.findClassIfExists(
                    "com.miui.server.input.util.ShortCutActionsUtils", cl)
            if (type == null) { XposedBridge.log("NailongHook: no ShortCutActionsUtils"); return }
            for (m in type.declaredMethods) {
                if (m.name != "triggerFunction") continue
                hookReflective(m, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val fn = if (param.args.size > 0) param.args[0] else null
                        val src = if (param.args.size > 1) param.args[1] else null
                        if ("launch_voice_assistant" != fn) return
                        if ("long_press_power_key" != src
                                && "imperceptible_press_power_key" != src) return
                        val now = SystemClock.uptimeMillis()
                        if (now - lastPowerAt < 1500) { param.setResult(true); return }
                        lastPowerAt = now
                        try {
                            val ctx = XposedHelpers.getObjectField(
                                    param.thisObject, "mContext") as Context?
                            if (ctx != null && wakeNailong(ctx)) {
                                XposedBridge.log("NailongHook: power long-press -> nailong")
                                param.setResult(true)
                            }
                        } catch (t: Throwable) {
                            XposedBridge.log("NailongHook power failed: " + t)
                        }
                    }
                })
                XposedBridge.log("NailongHook: hooked triggerFunction " + m)
            }
        } catch (t: Throwable) { XposedBridge.log("NailongHook power: " + t) }
    }

    private fun wakeNailong(ctx: Context): Boolean {
        // 先写回默认助理，再拉奶龙通话页（会话页由助理分发时也会出现）
        try {
            Settings.Secure.putString(ctx.contentResolver,
                    "assistant", ME + "/com.nailong.shell.NailongVoiceInteractionService")
            Settings.Secure.putString(ctx.contentResolver,
                    "voice_interaction_service",
                    ME + "/com.nailong.shell.NailongVoiceInteractionService")
        } catch (ignored: Throwable) {}
        val i = Intent("com.nailong.shell.WAKE")
        i.component = ComponentName(ME, "com.nailong.shell.ShellService")
        try { ctx.startForegroundService(i) } catch (t: Throwable) { ctx.startService(i) }
        return true
    }

    private fun hookIsland(cl: ClassLoader) {
        val hooked = HashSet<String>()
        for (cn in ISLAND_CLASSES) {
            val type = XposedHelpers.findClassIfExists(cn, cl) ?: continue
            try {
                val before = hooked.size; hookIslandClass(type, hooked)
                if (hooked.size > before) islandDone.add(cn)
            } catch (t: Throwable) { XposedBridge.log("NailongHook island init " + cn + ": " + t) }
        }
        XposedBridge.log("NailongHook island hooked=" + hooked)
        startPluginLoaderPoll()
        // 插件类由 PluginInstance 用独立 ClassLoader 在 SystemUI 进程内加载，
        // handleLoadPackage 触发不到；监听 loadClass，目标类出现即 Hook。
        try {
            val load = ClassLoader::class.java.getDeclaredMethod("loadClass", String::class.java)
            hookReflective(load, object : XC_MethodHook() {
                override fun afterHookedMethod(p: MethodHookParam) {
                    val name = if (p.args.size > 0) p.args[0] else null
                    if (name !is String) return
                    val cn = name
                    var want = false
                    for (s in ISLAND_CLASSES) if (s == cn) want = true
                    if (!want) return
                    val r = p.result
                    if (r is Class<*>) {
                        val h = HashSet<String>()
                        try { hookIslandClass(r, h) } catch (t: Throwable) {
                            XposedBridge.log("NailongHook island late " + cn + ": " + t)
                        }
                        if (h.isNotEmpty()) synchronized(islandDone) { islandDone.add(cn) }
                        XposedBridge.log("NailongHook island late hooked=" + h)
                    }
                }
            })
            try {
                val load2 = ClassLoader::class.java.getDeclaredMethod(
                        "loadClass", String::class.java, java.lang.Boolean.TYPE)
                hookReflective(load2, object : XC_MethodHook() {
                    override fun afterHookedMethod(p: MethodHookParam) {
                        val name = if (p.args.size > 0) p.args[0] else null
                        if (name !is String) return
                        val cn = name; var want = false
                        for (x in ISLAND_CLASSES) if (x == cn) want = true
                        if (!want) return
                        val r = p.result
                        if (r is Class<*>) {
                            val h = HashSet<String>()
                            try { hookIslandClass(r, h) } catch (t: Throwable) {
                                XposedBridge.log("NailongHook island late2 " + cn + ": " + t)
                            }
                            if (h.isNotEmpty()) synchronized(islandDone) { islandDone.add(cn) }
                            XposedBridge.log("NailongHook island late2 hooked=" + h)
                        }
                    }
                })
            } catch (t: Throwable) { XposedBridge.log("NailongHook watcher2: " + t) }
            XposedBridge.log("NailongHook island loadClass watcher on")
        } catch (t: Throwable) { XposedBridge.log("NailongHook watcher: " + t) }
    }

    /** 插件类由独立 PluginClassLoader 加载且其 loadClass 覆写绕过 ClassLoader.loadClass 钩子，
        故轮询 ActivityThread.mPackages 拿到 miui.systemui.plugin 的 LoadedApk 类加载器再 Hook。 */
    private fun startPluginLoaderPoll() {
        synchronized(NailongHook::class.java) { if (pollStarted) return; pollStarted = true }
        val t = Thread(Runnable {
            for (i in 0 until 180) {
                try {
                    val at = Class.forName("android.app.ActivityThread")
                    val cur = at.getMethod("currentActivityThread").invoke(null)
                    if (cur != null) {
                        for (field in arrayOf("mPackages", "mResourcePackages")) {
                            try {
                                val f = at.getDeclaredField(field)
                                f.isAccessible = true
                                val map = f.get(cur)
                                if (map !is Map<*, *>) continue
                                for (en in map.entries) {
                                    if ("miui.systemui.plugin" != (en.key).toString()) continue
                                    val ref = en.value
                                    val loadedApk = if (ref is Reference<*>) ref.get() else ref
                                    if (loadedApk == null) continue
                                    val gcl = loadedApk.javaClass.getMethod("getClassLoader")
                                    val pcl = gcl.invoke(loadedApk) as ClassLoader?
                                    if (pcl == null) continue
                                    XposedBridge.log("NailongHook plugin loader=" + pcl)
                                    for (cn in ISLAND_CLASSES) {
                                        val type = XposedHelpers.findClassIfExists(cn, pcl)
                                                ?: continue
                                        val h = HashSet<String>()
                                        try { hookIslandClass(type, h) } catch (e2: Throwable) {
                                            XposedBridge.log("NailongHook island poll " + cn + ": " + e2); continue
                                        }
                                        if (h.isNotEmpty()) synchronized(islandDone) { islandDone.add(cn) }
                                        XposedBridge.log("NailongHook island poll hooked=" + h)
                                    }
                                }
                            } catch (ignored: Throwable) {}
                        }
                    }
                    synchronized(islandDone) {
                        if (islandDone.contains(
                                "miui.systemui.notification.NotificationSettingsManager")) {
                            XposedBridge.log("NailongHook poll done")
                            return@Runnable
                        }
                    }
                } catch (th: Throwable) {
                    XposedBridge.log("NailongHook poll: " + th)
                }
                try { Thread.sleep(2000) } catch (ie: InterruptedException) { return@Runnable }
            }
            XposedBridge.log("NailongHook poll timeout done=" + islandDone)
        }, "nailong-island-poll")
        t.isDaemon = true
        t.start()
    }

    // ---- Muse 进程内直读官网胶囊（用户 root+LSPosed 路线确认）----
    // 只读胶囊状态行文字 + 头像位置，广播回奶龙上岛；不读聊天内容、不碰账号数据。
    private fun hookMuse(cl: ClassLoader) {
        try {
            val act = XposedHelpers.findClassIfExists("android.app.Activity", cl) ?: return
            val onResume = act.getDeclaredMethod("onResume")
            hookReflective(onResume, object : XC_MethodHook() {
                override fun afterHookedMethod(p: MethodHookParam) {
                    startMusePoll(p.thisObject as Activity)
                }
            })
            val onPause = act.getDeclaredMethod("onPause")
            hookReflective(onPause, object : XC_MethodHook() {
                override fun afterHookedMethod(p: MethodHookParam) {
                    musePolling = false
                }
            })
            XposedBridge.log("NailongHook muse capsule reader hooked")
        } catch (t: Throwable) { XposedBridge.log("NailongHook hookMuse: " + t) }
    }

    private fun startMusePoll(activity: Activity) {
        if (musePolling) return
        musePolling = true
        val h = Handler(Looper.getMainLooper())
        val tick = arrayOfNulls<Runnable>(1)
        tick[0] = Runnable {
            if (!musePolling) return@Runnable
            try {
                val wv = findWebView(activity.window.decorView)
                if (wv != null) {
                    wv.evaluateJavascript(CAPSULE_JS) { value ->
                        try { sendCapsule(activity, wv, value) }
                        catch (t: Throwable) { XposedBridge.log("NailongHook capsule send: " + t) }
                    }
                }
            } catch (t: Throwable) { XposedBridge.log("NailongHook capsule poll: " + t) }
            h.postDelayed(tick[0]!!, 700)
        }
        h.post(tick[0]!!)
    }

    private fun findWebView(v: View): WebView? {
        if (v is WebView) return v
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                val r = findWebView(v.getChildAt(i))
                if (r != null) return r
            }
        }
        return null
    }

    @Throws(Exception::class)
    private fun sendCapsule(ctx: Context, wv: WebView, value: String?) {
        if (value == null || "null" == value) return
        val parsed = JSONTokener(value).nextValue()
        val o = if (parsed is String) JSONObject(parsed) else parsed as JSONObject
        if (o.optInt("ok") != 1) return
        val status = o.optString("status", "")
        val dpr = o.optDouble("dpr", 1.0)
        val loc = IntArray(2)
        wv.getLocationOnScreen(loc)
        val i = Intent("com.nailong.shell.OFFICIAL")
        i.component = ComponentName(ME, "com.nailong.shell.OfficialReceiver")
        i.putExtra("text", status)
        val av: JSONArray? = o.optJSONArray("avatar")
        val mu: JSONArray? = o.optJSONArray("muse")
        var rect: DoubleArray? = null
        if (av != null && av.length() == 4) {
            rect = doubleArrayOf(av.getDouble(0), av.getDouble(1), av.getDouble(2), av.getDouble(3))
        } else if (mu != null && mu.length() == 4) {
            // 头像元素没找到：按胶囊几何兜底（Muse 名字上方居中方块）
            val cx = (mu.getDouble(0) + mu.getDouble(2)) / 2
            val d = o.optDouble("vw", 400.0) * 0.15
            val cy = (mu.getDouble(1) + mu.getDouble(3)) / 2 - o.optDouble("vw", 400.0) * 0.105
            rect = doubleArrayOf(cx - d / 2, cy - d / 2, cx + d / 2, cy + d / 2)
        }
        if (rect != null) {
            i.putExtra("al", (loc[0] + rect[0] * dpr).toInt())
            i.putExtra("at", (loc[1] + rect[1] * dpr).toInt())
            i.putExtra("ar", (loc[0] + rect[2] * dpr).toInt())
            i.putExtra("ab", (loc[1] + rect[3] * dpr).toInt())
        }
        ctx.sendBroadcast(i)
    }

    companion object {
        private const val ME = "com.nailong.shell"

        @Volatile
        private var lastPowerAt: Long = 0

        // 岛鉴权候选类（dex 分析确认后增补）
        @JvmField
        val ISLAND_CLASSES: Array<String> = arrayOf(
            // dex 实证：canPassXMSPermission(String)Z 在此，true 时 fetchAuthResult 直接 onAuthSuccess
            "miui.systemui.notification.NotificationSettingsManager",
            "miui.systemui.notification.auth.AuthManager",
            "miui.systemui.notification.focus.FocusNotifUtils",
            "miui.systemui.clouddata.NotificationCloudData\$Companion",
            "miui.systemui.notification.focus.FocusNotificationController",
            "miui.systemui.notification.focus.FocusNotificationController\$inflateCallBack\$1",
        )

        private val islandDone: MutableSet<String> = HashSet()
        private val islandHookedClasses: MutableSet<Class<*>> =
                Collections.newSetFromMap(IdentityHashMap<Class<*>, Boolean>())

        @Volatile
        private var pollStarted: Boolean = false

        @Volatile
        private var musePolling: Boolean = false

        private val CAPSULE_JS: String =
            "(function(){try{" +
            "var els=document.querySelectorAll('*');var muse=null;" +
            "for(var i=0;i<els.length;i++){var e=els[i];" +
            "if(e.children.length===0&&(e.textContent.trim()==='Muse'||e.textContent.trim()==='奶龙')){var r=e.getBoundingClientRect();" +
            "if(r.top<innerHeight*0.4&&r.left>innerWidth*0.2&&r.right<innerWidth*0.8){muse=e;break;}}}" +
            "if(!muse)return JSON.stringify({ok:0});" +
            "var mr=muse.getBoundingClientRect();var status='';" +
            "for(var i=0;i<els.length;i++){var e=els[i];if(e.children.length>0)continue;" +
            "var t=e.textContent.trim();if(!t||t==='Muse'||t==='奶龙'||t.length>26||/[。！？]/.test(t))continue;" +
            "var r=e.getBoundingClientRect();" +
            "if(r.top>=mr.top-5&&r.top<mr.top+100&&r.height>0&&r.height<55" +
            "&&Math.abs((r.left+r.right)/2-(mr.left+mr.right)/2)<innerWidth*0.22){status=t;break;}}" +
            "var av=null,best=1e9;var imgs=document.querySelectorAll('img,canvas,svg,video');" +
            "for(var i=0;i<imgs.length;i++){var r=imgs[i].getBoundingClientRect();" +
            "if(r.width<36||r.width>innerWidth*0.4||r.height<36||r.height>innerWidth*0.4)continue;" +
            "if(r.bottom>mr.top+70)continue;" +
            "var d=Math.abs((r.left+r.right)/2-(mr.left+mr.right)/2)+Math.abs(r.bottom-mr.top);" +
            "if(d<best){best=d;av=r;}}" +
            "return JSON.stringify({ok:1,status:status," +
            "muse:[mr.left,mr.top,mr.right,mr.bottom]," +
            "avatar:av?[av.left,av.top,av.right,av.bottom]:null," +
            "vw:innerWidth,vh:innerHeight,dpr:devicePixelRatio});" +
            "}catch(e){return JSON.stringify({ok:0,err:String(e)})}})()"

        @JvmStatic
        fun hookReflective(m: Member, h: XC_MethodHook) {
            try {
                for (mm in XposedBridge::class.java.declaredMethods) {
                    if (mm.name == "hookMethod" && mm.parameterTypes.size == 2) {
                        mm.isAccessible = true; mm.invoke(null, m, h); return
                    }
                }
                XposedBridge.log("NailongHook: no hookMethod reflective")
            } catch (t: Throwable) { XposedBridge.log("NailongHook hookReflective: " + t) }
        }

        // 精确按名+签名 Hook：禁止 getDeclaredMethods()，它会解析全部方法签名，
        // 插件类引用缺失的 plugins 接口时抛 NoClassDefFoundError 整类失败（19:49 实证）。
        @JvmStatic
        fun hookIslandClass(type: Class<*>, hooked: MutableSet<String>) {
            synchronized(islandHookedClasses) {
                if (islandHookedClasses.contains(type)) return
                islandHookedClasses.add(type)
            }
            val cn = type.name
            XposedBridge.log("NailongHook hookIslandClass " + cn + " loader=" + type.classLoader)
            // canPassXMSPermission(String)Z / canCustomFocus(String)Z：只放行奶龙
            for (n in arrayOf("canPassXMSPermission", "canCustomFocus")) {
                try {
                    val m = type.getDeclaredMethod(n, String::class.java)
                    hookReflective(m, object : XC_MethodHook() {
                        override fun beforeHookedMethod(p: MethodHookParam) {
                            if (p.args.size > 0 && ME == p.args[0]) {
                                XposedBridge.log("NailongHook " + n + " pass nailong")
                                p.setResult(true)
                            }
                        }
                    })
                    hooked.add(cn + "." + n)
                } catch (t: Throwable) { XposedBridge.log("NailongHook " + cn + "." + n + ": " + t) }
            }
            // canShowFocus(Context,String)Z / canShowFocus(Context,String,StatusBarNotification)Z
            try {
                var sbn: Class<*>? = null
                try {
                    sbn = Class.forName("android.service.notification.StatusBarNotification",
                            false, type.classLoader)
                } catch (ignored: Throwable) {}
                var m: Method? = null
                try {
                    m = type.getDeclaredMethod("canShowFocus", Context::class.java, String::class.java)
                } catch (ignored: Throwable) {
                    if (sbn != null) m = type.getDeclaredMethod("canShowFocus",
                            Context::class.java, String::class.java, sbn)
                }
                val canShowFocus = m
                if (canShowFocus != null) {
                    hookReflective(canShowFocus, object : XC_MethodHook() {
                        override fun beforeHookedMethod(p: MethodHookParam) {
                            for (a in p.args) if (ME == a) { p.setResult(true); return }
                        }
                    })
                    hooked.add(cn + ".canShowFocus")
                }
            } catch (t: Throwable) { XposedBridge.log("NailongHook " + cn + ".canShowFocus: " + t) }
            // getFocusWhitelist(Context)List：把奶龙加进白名单
            try {
                val m = type.getDeclaredMethod("getFocusWhitelist", Context::class.java)
                hookReflective(m, object : XC_MethodHook() {
                    override fun afterHookedMethod(p: MethodHookParam) {
                        val r = p.result
                        if (r is Collection<*>
                                && !(r as Collection<Any?>).contains(ME)) {
                            try {
                                (r as MutableCollection<Any?>).add(ME)
                            } catch (t: Throwable) {
                                val copy = ArrayList<Any?>(r as Collection<Any?>)
                                copy.add(ME); p.setResult(copy)
                            }
                        }
                    }
                })
                hooked.add(cn + ".getFocusWhitelist")
            } catch (t: Throwable) { XposedBridge.log("NailongHook " + cn + ".getFocusWhitelist: " + t) }
            // onAuthFailed(String,String)V：奶龙的鉴权失败直接吞掉（兜底）
            try {
                val m = type.getDeclaredMethod("onAuthFailed", String::class.java, String::class.java)
                hookReflective(m, object : XC_MethodHook() {
                    override fun beforeHookedMethod(p: MethodHookParam) {
                        for (a in p.args)
                            if (a != null && (a).toString().contains(ME)) {
                                XposedBridge.log("NailongHook suppress onAuthFailed nailong")
                                p.setResult(null); return
                            }
                    }
                })
                hooked.add(cn + ".onAuthFailed")
            } catch (t: Throwable) { XposedBridge.log("NailongHook " + cn + ".onAuthFailed: " + t) }
            // AuthManager：云鉴权入口。canPassXMSPermission 实测未被调用，auth() 直连 XMS。
            if (cn.endsWith(".auth.AuthManager")) {
                try {
                    val cb = Class.forName(
                        "miui.systemui.notification.focus.InflateAndAuthCallBack",
                        false, type.classLoader)
                    val m = type.getDeclaredMethod("auth", Context::class.java,
                            String::class.java, String::class.java, cb)
                    hookReflective(m, object : XC_MethodHook() {
                        override fun beforeHookedMethod(p: MethodHookParam) {
                            val a1 = (p.args[1]).toString()
                            val a2 = (p.args[2]).toString()
                            XposedBridge.log("NailongHook AuthManager.auth a1=" + a1 + " a2=" + a2)
                            if (ME != a1 && ME != a2) return
                            val key = if (ME == a1) a2 else a1
                            try {
                                val callback = p.args[3]
                                callback.javaClass.getMethod("onAuthSuccess",
                                        String::class.java, String::class.java)
                                        .invoke(callback, key, ME)
                                XposedBridge.log("NailongHook AuthManager.auth pass nailong key=" + key)
                            } catch (t: Throwable) {
                                XposedBridge.log("NailongHook AuthManager.auth cb: " + t)
                            }
                            p.setResult(null)
                        }
                    })
                    hooked.add(cn + ".auth")
                    val m2 = type.getDeclaredMethod("postAuthResult", String::class.java,
                            String::class.java, Boolean::class.javaObjectType, cb)
                    hookReflective(m2, object : XC_MethodHook() {
                        override fun beforeHookedMethod(p: MethodHookParam) {
                            for (a in p.args)
                                if (a != null && (a).toString().contains(ME)) {
                                    p.args[2] = java.lang.Boolean.TRUE
                                    XposedBridge.log("NailongHook postAuthResult force true nailong")
                                    return
                                }
                        }
                    })
                    hooked.add(cn + ".postAuthResult")
                } catch (t: Throwable) { XposedBridge.log("NailongHook AuthManager: " + t) }
                try {
                    val m = type.getDeclaredMethod("syncAuth", Context::class.java, String::class.java)
                    hookReflective(m, object : XC_MethodHook() {
                        override fun beforeHookedMethod(p: MethodHookParam) {
                            if (ME == p.args[1]) p.setResult(true)
                        }
                    })
                    hooked.add(cn + ".syncAuth")
                } catch (t: Throwable) { XposedBridge.log("NailongHook syncAuth: " + t) }
                try {
                    val m = type.getDeclaredMethod("checkStatusAvailable",
                            String::class.java, Context::class.java)
                    hookReflective(m, object : XC_MethodHook() {
                        override fun beforeHookedMethod(p: MethodHookParam) {
                            if (ME == p.args[0]) p.setResult(true)
                        }
                    })
                    hooked.add(cn + ".checkStatusAvailable")
                } catch (t: Throwable) { XposedBridge.log("NailongHook checkStatus: " + t) }
            }
        }
    }
}
