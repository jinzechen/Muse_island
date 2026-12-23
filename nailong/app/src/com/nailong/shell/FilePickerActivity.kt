package com.nailong.shell

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.webkit.ValueCallback
import android.webkit.WebChromeClient

/**
 * 上传隐身（2026-12-21 十四问）。
 *
 * 真机日志证明选择器其实起来了（START 成功又 Displayed），是被官网
 * WebView 的 overlay 窗和会话窗两层盖住。窗口层级就这么定的，overlay
 * 永远压在 Activity 之上，所以「把选择器抬高」不成立，只能奶龙自己让开。
 *
 * 顺序学 Sovervox（GPL-3.0，只学它踩过坑定下来的顺序，代码自己写）：
 * 1. 会话还亮着的时候先记现场、先起选择器。起失败什么都别藏，回调交 null，
 *    页面原样——藏早了不但可能起不来，还会把用户扔在空白屏上。
 * 2. 起成功了再隐身：岛临时 INVISIBLE，会话走自己的 hide() 入口（不能复用
 *    collapse()，它有岛接不住就不收的拦截；上传要无条件让路）。现成的
 *    returnToOverlay() 把 WebView 挪到屏外，同一个实例不拆窗、不重载、
 *    不 onPause，通话在屏外照常跑。用户拍板选文件期间不静音，声音照常出。
 * 3. 选完和取消走同一条回路。结果先交回网页（屏外定时器照跑是奶龙自己
 *    测过的，上传不用等露脸；取消也要交 null，不然 file input 卡死再点
 *    没反应），再撤临时任务，延迟 260ms 带恢复标志把会话叫回来。260ms 是
 *    给底下那个 App 回前台的时间，选完要落回原 App 上面，不落桌面。
 * 4. 恢复走 showSession(bundle, 0)，不用带截图标志的 showNailong()。
 *    现场跟着 Bundle 和静态走，不只放会话实例字段——hide() 后系统有权
 *    回收会话，下次可能是新实例。
 *
 * 兜底：恢复失败岛先亮回来、日志留痕，长按总能回来；选择器任务被划掉没
 * 回结果，onDestroy 补交 null 并触发恢复，奶龙不能永久隐身。
 */
class FilePickerActivity : Activity() {
    private var delivered = false
    private var launchedPicker = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) {
            // 旋转/内存回收后重建：选择器还在上面，等结果回调，别再发一个
            launchedPicker = true
            RunLog.i("上传", "跳板被系统重建，不重发选择器，等结果")
            return
        }
        val types = intent.getStringArrayExtra("types")?.filter { it.contains("/") }?.toTypedArray()
        val pick = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = if (types != null && types.size == 1) types[0] else "*/*"
            if (types != null && types.size > 1) putExtra(Intent.EXTRA_MIME_TYPES, types)
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, intent.getBooleanExtra("multi", false))
        }
        try {
            startActivityForResult(pick, 42)
            launchedPicker = true
            RunLog.i("上传", "系统选择器已拉起 multi=" + intent.getBooleanExtra("multi", false) +
                " types=" + (types?.joinToString(",") ?: "全部"))
        } catch (e: Exception) {
            // 选择器没起来：奶龙这时已经隐身了（跳板起来就算启动成功），
            // 所以必须走同一条回路把人叫回来，不能只 finish
            Log.w(TAG, "picker launch", e)
            RunLog.i("上传", "系统选择器拉不起来：" + e.javaClass.simpleName + "，交 null 并把奶龙叫回来")
            finishWith(null, "选择器起不来")
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != 42) return
        var uris: Array<Uri>? = null
        if (resultCode == RESULT_OK && data != null) {
            val list = ArrayList<Uri>()
            val clip = data.clipData
            if (clip != null) for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let { list.add(it) }
            if (list.isEmpty()) data.data?.let { list.add(it) }
            if (list.isNotEmpty()) uris = list.toTypedArray()
        }
        // 只记条数。文件名和内容不进日志
        RunLog.i("上传", "选择器回来 result=" + (if (resultCode == RESULT_OK) "OK" else "取消") +
            " 文件" + (uris?.size ?: 0) + "个 原生模式=" + intent.getBooleanExtra("native", false))
        val picked = uris?.firstOrNull()
        if (intent.getBooleanExtra("native", false) && uris != null && uris.isNotEmpty()) {
            // 原生加号：只拷用户亲手选中的这一个进发送队列，拷完才撤任务
            // （Uri 授权挂在这次回路上）。后台经已登录页面发送，全程不进
            // 网页、不断通话不静音。超限/类型不对的人话留给长按页上屏
            Thread {
                // v41 多选:逐个进队列(上限10个),拒的汇总一句人话
                val notices = ArrayList<String>()
                for (u in uris.take(10)) {
                    try { SendQueue.enqueuePickedFile(applicationContext, u)?.let { notices.add(it) } }
                    catch (e: Exception) { notices.add("有一个文件没处理成，没发。") }
                }
                if (uris.size > 10) notices.add("一次最多发 10 个，多出来的没发。")
                val notice = if (notices.isEmpty()) null else notices.joinToString(" ")
                if (notice != null) pendingNotice = notice
                main.post { finishWith(null, "原生选好了") }
            }.apply { isDaemon = true }.start()
            return
        }
        finishWith(uris, if (uris != null) "选好了" else "取消了")
    }

    override fun onDestroy() {
        if (!delivered && launchedPicker && !isChangingConfigurations) {
            // 任务被划掉/系统回收，没等到结果：补交 null 再叫奶龙回来
            RunLog.i("上传", "跳板没等到结果就被销毁，补交 null 并恢复，奶龙不永久隐身")
            delivered = true
            deliver(null)
            scheduleRestore("跳板被销毁兜底", 0)
        }
        super.onDestroy()
    }

    /** 选完、取消、起不来，三种结局同一条回路：先交网页，再回来。 */
    private fun finishWith(uris: Array<Uri>?, why: String) {
        if (delivered) { finish(); return }
        delivered = true
        deliver(uris)                       // 1. 先交回网页，屏外也能收
        try { finishAndRemoveTask() } catch (e: Exception) { finish() }  // 2. 撤临时任务，不留空任务
        scheduleRestore(why, uris?.size ?: 0)  // 3. 延迟带标志回来
    }

    private fun deliver(uris: Array<Uri>?) {
        val cb = pending; pending = null
        if (cb == null && !intent.getBooleanExtra("native", false))
            RunLog.i("上传", "交结果时网页回调已经没了（页面被回收？）")
        try { cb?.onReceiveValue(uris) } catch (e: Exception) { Log.w(TAG, "deliver", e) }
    }

    private fun scheduleRestore(why: String, fileCount: Int) {
        val s = scene
        if (s == null) {
            // 没隐身过（网页在独立 Activity 里之类），不用恢复，也别乱叫会话
            RunLog.i("上传", "这次没隐身过，不需要恢复 why=" + why)
            return
        }
        main.postDelayed({ restore(s, why, fileCount, attempt = 1) }, 260)
    }

    /** 隐身前的现场。放静态加 Bundle 双份，会话被回收也不丢。 */
    data class Scene(val webMode: Boolean, val inCall: Boolean, val at: Long)

    /**
     * Session 注册的钩子。WebCapsule 的 onShowFileChooser 直接调 show()，
     * 隐身编排收在这里，WebCapsule 一行不用动。
     * snapshot() 在会话没在场时返回 null —— 那种情况（独立网页 Activity）
     * 根本没有要让路的人，别乱藏。
     */
    interface SessionHook {
        fun snapshotForPicker(): Scene?
        /** 无条件让路：hideReason="file-picker" 后直接 hide()，不走 collapse()。 */
        fun stealthForPicker()
    }
    companion object {
        private const val TAG = "NailongFilePicker"
        private val main = Handler(Looper.getMainLooper())

        // 恢复标志的键，Session.onShow 认这一套，别在两边各写一份字符串
        const val KEY_RESTORE = "nailong.restore"
        const val RESTORE_FILE_PICKER = "file-picker"
        const val KEY_WEB_MODE = "nailong.restore.webMode"
        const val KEY_IN_CALL = "nailong.restore.inCall"
        const val KEY_FILES = "nailong.restore.files"
        const val KEY_AT = "nailong.restore.at"

        @Volatile var pending: ValueCallback<Array<Uri>>? = null

        /** 原生选文件被拒/被压缩的人话，长按页恢复时取走上屏。 */
        @Volatile var pendingNotice: String? = null

        /**
         * 原生加号直起系统选择器（第 3 段）。旧写法是露出网页让用户点
         * 官网的加号，用户当场否了。隐身编排跟网页那条完全共用：选择器
         * 起成功才让路（状态机 PICKER），选完带恢复标志回长按页。只选
         * 一个文件，一条消息一份附件；类型先放图片和常见文档。
         */
        fun showNative(ctx: Context): Boolean {
            if (LockGate.blocked(ctx, "选文件")) return false
            val hook = sessionHook
            val scene0 = try { hook?.snapshotForPicker() } catch (e: Exception) { null }
            val i = Intent(ctx, FilePickerActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            i.putExtra("native", true)
            i.putExtra("types", FilePolicy.pickerTypes())
            i.putExtra("multi", true) // v41 用户:添加文件开放多选
            val started = try { ctx.startActivity(i); true }
                catch (e: Exception) { Log.w(TAG, "showNative", e); false }
            if (!started) {
                RunLog.i("上传", "原生选择器跳板起不来，奶龙原样不动")
                return false
            }
            if (scene0 == null || hook == null) { scene = null; return true }
            // 回长按页不回网页：用户全程没进过网页
            scene = scene0.copy(webMode = false)
            main.post {
                IslandGate.setTempHidden(true, "原生选文件隐身")
                    main.postDelayed({ if (scene == null) IslandGate.setTempHidden(false, "岛恢复看门狗") }, 15000)
                try { hook.stealthForPicker() } catch (e: Exception) {
                    IslandGate.setTempHidden(false, "隐身失败把岛放回来"); scene = null
                    return@post
                }
                RunLog.i("上传", "原生选择器起成功才隐身，通话不断不静音，WebView不重载，选完回长按页")
            }
            return true
        }

        @Volatile private var scene: Scene? = null

        @Volatile var sessionHook: SessionHook? = null

        fun show(ctx: Context, cb: ValueCallback<Array<Uri>>,
                 params: WebChromeClient.FileChooserParams?): Boolean {
            if (LockGate.blocked(ctx, "网页选文件")) return false
            try { pending?.onReceiveValue(null) } catch (ignored: Exception) {}
            pending = cb
            val hook = sessionHook
            val s = try { hook?.snapshotForPicker() } catch (e: Exception) {
                Log.w(TAG, "snapshot", e); null
            }
            val i = Intent(ctx, FilePickerActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                i.putExtra("types", params?.acceptTypes)
                i.putExtra("multi", params?.mode == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE)
            } catch (ignored: Exception) {}
            val started = try { ctx.startActivity(i); true }
                catch (e: Exception) { Log.w(TAG, "show", e); false }
            if (!started) {
                // 起失败就什么都别藏。回调交还给调用方处理（返回 false 网页自己收）
                pending = null
                RunLog.i("上传", "跳板起不来，奶龙原样不动，不隐身")
                return false
            }
            if (s == null || hook == null) {
                scene = null
                RunLog.i("上传", "会话没在场，选择器照常开，不需要隐身")
                return true
            }
            scene = s
            // 选择器已经在路上了，这才让路。岛先走（字幕全无，不闪一层岛字幕），
            // 再藏会话；onHide 现成的 returnToOverlay() 把 WebView 挪屏外。
            // 通话、麦克风、定时器一概不碰——用户拍板不静音。
            // 隐身推到下一条主线程消息：现在还站在 WebView 的 onShowFileChooser
            // 回调里，回调没返回就挪 WebView 的窗没必要冒这个险。晚一帧而已，
            // 选择器这时还没画出来
            main.post {
                IslandGate.setTempHidden(true, "选文件隐身")
                // 岛恢复看门狗:选择器回来/超时都确保岛亮回,不永久隐身
                main.postDelayed({ if (scene == null) IslandGate.setTempHidden(false, "岛恢复看门狗") }, 15000)
                try { hook.stealthForPicker() } catch (e: Exception) {
                    Log.w(TAG, "stealth", e)
                    IslandGate.setTempHidden(false, "隐身失败把岛放回来")
                    scene = null
                    RunLog.i("上传", "隐身这一步抛了异常，岛已放回，选择器可能被盖住：" + e.javaClass.simpleName)
                    return@post
                }
                RunLog.i("上传", "选择器起成功才隐身 现场=网页模式" + s.webMode + "/通话" + s.inCall +
                    " 岛和整页一起走，通话不断不静音，WebView不重载")
            }
            return true
        }

        private fun restore(s: Scene, why: String, fileCount: Int, attempt: Int) {
            val svc = NailongVoiceInteractionService.instance
            if (svc == null) {
                if (attempt == 1) {
                    RunLog.i("上传", "恢复时助理服务没绑上，800ms 后再试一次 why=" + why)
                    main.postDelayed({ restore(s, why, fileCount, 2) }, 800)
                    return
                }
                // 实在回不来：文件已经交回网页了，岛亮回来，用户长按就能看到
                scene = null
                IslandGate.setTempHidden(false, "恢复失败，岛先回来")
                RunLog.i("上传", "恢复失败（助理服务没绑上）。文件已交回网页，岛已亮回，长按能回来 why=" + why)
                return
            }
            val b = Bundle().apply {
                putString(KEY_RESTORE, RESTORE_FILE_PICKER)
                putBoolean(KEY_WEB_MODE, s.webMode)
                putBoolean(KEY_IN_CALL, s.inCall)
                putInt(KEY_FILES, fileCount)
                putLong(KEY_AT, s.at)
            }
            val ok = try { svc.showSession(b, 0); true }
                catch (e: Exception) { Log.w(TAG, "restore showSession", e); false }
            if (ok) {
                scene = null
                RunLog.i("上传", "带恢复标志叫会话回来 why=" + why + " 文件" + fileCount +
                    "个 回网页模式=" + s.webMode + " 隐身共" +
                    (System.currentTimeMillis() - s.at) + "ms（不截图、不拨号、不重载）")
            } else if (attempt == 1) {
                main.postDelayed({ restore(s, why, fileCount, 2) }, 800)
            } else {
                scene = null
                IslandGate.setTempHidden(false, "恢复两次都失败，岛先回来")
                RunLog.i("上传", "showSession 两次都失败。文件已交回网页，岛已亮回，长按能回来")
            }
        }

        /**
         * 会话以正常方式（长按）露面时调：选择器还开着用户就长按了，
         * 说明他想先回来。岛的临时隐身当场解除，现场记录留着——选择器
         * 之后真回来时照样走恢复回路，回调不悬空。
         */
        fun onSessionShownNormally() {
            if (scene != null) {
                RunLog.i("上传", "选择器还开着用户就长按回来了，解除岛隐身，回调留着等选择器")
                IslandGate.setTempHidden(false, "用户长按先回来")
            }
        }
    }
}
