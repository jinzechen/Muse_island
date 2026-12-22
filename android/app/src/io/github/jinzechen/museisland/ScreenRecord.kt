package io.github.jinzechen.museisland

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.view.WindowManager
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** s173 录屏状态单例：面板钮/通知/服务同源，不发明假状态。 */
object ScreenRecordState {
    @Volatile var recording = false
    @Volatile var startedAt = 0L
    @Volatile var notice: String? = null
    private val listeners = ArrayList<() -> Unit>()
    fun addListener(l: () -> Unit) { synchronized(listeners) { if (!listeners.contains(l)) listeners.add(l) } }
    fun changed() {
        val copy = synchronized(listeners) { ArrayList(listeners) }
        Handler(Looper.getMainLooper()).post { copy.forEach { try { it() } catch (e: Exception) {} } }
    }
    fun elapsedText(): String {
        val s = ((System.currentTimeMillis() - startedAt) / 1000).coerceAtLeast(0)
        return String.format(Locale.US, "%d:%02d", s / 60, s % 60)
    }
}

/** 授权跳板：系统弹窗每次必弹（Android 14+ 单次 token），拒绝如实回话。 */
class ScreenRecordActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (ScreenRecordState.recording) {
            startService(Intent(this, ScreenRecordService::class.java).setAction(ScreenRecordService.ACTION_STOP))
            finish(); return
        }
        if (savedInstanceState != null) return
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        try {
            // s190:整屏直录,去掉单应用/整屏选项;同意弹窗系统规矩仍在
            val intent = if (Build.VERSION.SDK_INT >= 34)
                mpm.createScreenCaptureIntent(
                    MediaProjectionConfig.createConfigForDefaultDisplay())
            else @Suppress("DEPRECATION") mpm.createScreenCaptureIntent()
            @Suppress("DEPRECATION") startActivityForResult(intent, 73)
            RunLog.i("录屏", "系统授权弹窗已拉起 整屏无选项=" + (Build.VERSION.SDK_INT >= 34))
        } catch (e: Exception) {
            ScreenRecordState.notice = "录屏授权没拉起来：" + e.javaClass.simpleName
            ScreenRecordState.changed(); finish()
        }
    }

    @Deprecated("跳板模式与 FilePicker 同路")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != 73) { finish(); return }
        if (resultCode != RESULT_OK || data == null) {
            RunLog.i("录屏", "用户拒绝/取消授权，不录")
            ScreenRecordState.notice = "没录：录屏授权被取消了。想录再点一次录屏钮。"
            ScreenRecordState.changed(); finish(); return
        }
        val i = Intent(this, ScreenRecordService::class.java)
            .setAction(ScreenRecordService.ACTION_START)
            .putExtra("resultCode", resultCode).putExtra("data", data)
        try {
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(i) else startService(i)
            RunLog.i("录屏", "授权拿到，前台服务启动中")
        } catch (e: Exception) {
            ScreenRecordState.notice = "录屏服务没起来：" + e.javaClass.simpleName
            ScreenRecordState.changed()
        }
        finish()
    }

    companion object {
        fun toggle(ctx: Context): Boolean {
            if (ScreenRecordState.recording) {
                ctx.startService(Intent(ctx, ScreenRecordService::class.java)
                    .setAction(ScreenRecordService.ACTION_STOP))
                return true
            }
            if (LockGate.blocked(ctx, "录屏")) return false
            return try {
                ctx.startActivity(Intent(ctx, ScreenRecordActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); true
            } catch (e: Exception) { false }
        }
    }
}

class ScreenRecordService : Service() {
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var recorder: MediaRecorder? = null
    private var outUri: Uri? = null
    private var outFd: ParcelFileDescriptor? = null
    private var outFile: File? = null
    private val main = Handler(Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() {
            if (!ScreenRecordState.recording) return
            notifyNow(); ScreenRecordState.changed()
            main.postDelayed(this, 1000)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> { stopRecording("用户停止"); return START_NOT_STICKY }
            ACTION_START -> {
                if (ScreenRecordState.recording) return START_NOT_STICKY
                ensureChannel()
                // Android 14+：先前台（mediaProjection 类型）再 getMediaProjection
                try {
                    if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIF_ID, buildNotif(),
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
                    else startForeground(NOTIF_ID, buildNotif())
                } catch (e: Exception) {
                    RunLog.w("录屏", "前台启动失败:" + e.message)
                    fail("录屏没起来：" + e.javaClass.simpleName); return START_NOT_STICKY
                }
                val code = intent.getIntExtra("resultCode", 0)
                @Suppress("DEPRECATION")
                val data: Intent? = if (Build.VERSION.SDK_INT >= 33)
                    intent.getParcelableExtra("data", Intent::class.java)
                else intent.getParcelableExtra("data")
                if (data == null) { fail("录屏授权数据丢了，再点一次试试。"); return START_NOT_STICKY }
                try { startRecording(code, data) } catch (e: Exception) {
                    RunLog.w("录屏", "启动失败:" + e.javaClass.simpleName + " " + e.message)
                    fail("录屏没起来：" + e.javaClass.simpleName + "，文件没生成。")
                }
            }
            else -> { stopSelf(); return START_NOT_STICKY }
        }
        return START_NOT_STICKY
    }

    private fun startRecording(code: Int, data: Intent) {
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val proj = mpm.getMediaProjection(code, data)
            ?: throw IllegalStateException("projection null")
        projection = proj
        proj.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { main.post { stopRecording("系统停止了录屏") } }
        }, main)
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val (sw, sh) = if (Build.VERSION.SDK_INT >= 30) {
            val b = wm.currentWindowMetrics.bounds; b.width() to b.height()
        } else {
            @Suppress("DEPRECATION") val d = wm.defaultDisplay
            val p = android.graphics.Point(); @Suppress("DEPRECATION") d.getRealSize(p); p.x to p.y
        }
        val scale = minOf(1f, 720f / sw.coerceAtLeast(1))
        val w = ((sw * scale).toInt() / 2 * 2).coerceAtLeast(320)
        val h = ((sh * scale).toInt() / 2 * 2).coerceAtLeast(320)
        val name = "Island-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()) + ".mp4"
        openOutput(name)
        var withAudio = true
        var rec = buildRecorder(w, h, true)
        try { rec.prepare() } catch (e: Exception) {
            RunLog.w("录屏", "带麦准备失败，降级无声:" + e.message)
            try { rec.release() } catch (ignored: Exception) {}
            withAudio = false; rec = buildRecorder(w, h, false); rec.prepare()
        }
        recorder = rec
        display = proj.createVirtualDisplay("island-record", w, h,
            resources.displayMetrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, rec.surface, null, main)
            ?: throw IllegalStateException("virtual display null")
        rec.start()
        ScreenRecordState.recording = true
        ScreenRecordState.startedAt = System.currentTimeMillis()
        ScreenRecordState.notice = null
        ScreenRecordState.changed(); notifyNow(); main.postDelayed(ticker, 1000)
        RunLog.i("录屏", "开始录 ${w}x$h 30fps 麦克风=$withAudio 落点=" + (outUri ?: outFile?.name))
    }

    private fun openOutput(name: String) {
        if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, name)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/Island")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            if (uri != null) {
                outUri = uri
                outFd = contentResolver.openFileDescriptor(uri, "w")
                if (outFd != null) return
            }
        }
        val dir = File(getExternalFilesDir(null), "recordings").apply { mkdirs() }
        outFile = File(dir, name); outUri = null
    }

    private fun buildRecorder(w: Int, h: Int, audio: Boolean): MediaRecorder {
        val rec = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(this) else @Suppress("DEPRECATION") MediaRecorder()
        if (audio) rec.setAudioSource(MediaRecorder.AudioSource.MIC)
        rec.setVideoSource(MediaRecorder.VideoSource.SURFACE)
        rec.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
        val fd = outFd
        if (fd != null) rec.setOutputFile(fd.fileDescriptor)
        else rec.setOutputFile(outFile!!.absolutePath)
        rec.setVideoSize(w, h)
        rec.setVideoFrameRate(30)
        rec.setVideoEncodingBitRate(4_000_000)
        rec.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
        if (audio) {
            rec.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            rec.setAudioEncodingBitRate(96_000); rec.setAudioSamplingRate(44_100)
        }
        return rec
    }

    private fun stopRecording(why: String) {
        if (!ScreenRecordState.recording && recorder == null) { cleanup(); stopSelf(); return }
        val dur = ScreenRecordState.elapsedText()
        ScreenRecordState.recording = false
        main.removeCallbacks(ticker)
        var ok = true
        try { recorder?.stop() } catch (e: Exception) { ok = false; RunLog.w("录屏", "stop 失败:" + e.message) }
        cleanup()
        val uri = outUri; val file = outFile
        if (uri != null && Build.VERSION.SDK_INT >= 29) {
            try {
                contentResolver.update(uri, ContentValues().apply {
                    put(MediaStore.Video.Media.IS_PENDING, 0)
                }, null, null)
            } catch (e: Exception) { RunLog.w("录屏", "相册落点确认失败:" + e.message) }
        }
        RunLog.i("录屏", "停止 why=$why 时长=$dur ok=$ok 落点=" + (uri ?: file?.absolutePath))
        ScreenRecordState.changed()
        Thread {
            val notice = when {
                !ok -> "录屏停的时候出了岔子，文件可能不完整，已留在相册 Movies/Island。"
                uri != null -> SendQueue.enqueuePickedFile(applicationContext, uri)
                    ?: "录好了（$dur），已存相册 Movies/Island，正在发到长按页。"
                file != null -> "录好了（$dur），存在 " + file.absolutePath
                else -> "录屏文件没找到。"
            }
            ScreenRecordState.notice = notice; ScreenRecordState.changed()
        }.apply { isDaemon = true }.start()
        try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (ignored: Exception) {}
        stopSelf()
    }

    private fun cleanup() {
        try { recorder?.release() } catch (ignored: Exception) {}; recorder = null
        try { display?.release() } catch (ignored: Exception) {}; display = null
        try { projection?.stop() } catch (ignored: Exception) {}; projection = null
        try { outFd?.close() } catch (ignored: Exception) {}; outFd = null
    }

    private fun fail(msg: String) {
        ScreenRecordState.recording = false
        ScreenRecordState.notice = msg; ScreenRecordState.changed()
        cleanup()
        try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (ignored: Exception) {}
        stopSelf()
    }

    override fun onDestroy() {
        if (ScreenRecordState.recording) stopRecording("服务销毁")
        super.onDestroy()
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < 26) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL) == null)
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "录屏",
                NotificationManager.IMPORTANCE_LOW))
    }

    private fun buildNotif(): Notification {
        val stop = PendingIntent.getService(this, 73,
            Intent(this, ScreenRecordService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL)
            else @Suppress("DEPRECATION") Notification.Builder(this)
        return b.setSmallIcon(android.R.drawable.presence_video_online)
            .setContentTitle("录屏中 " + if (ScreenRecordState.recording) ScreenRecordState.elapsedText() else "")
            .setContentText("点停止结束，录完自动发到长按页")
            .setOngoing(true).setOnlyAlertOnce(true)
            .addAction(android.R.drawable.ic_media_pause, "停止", stop)
            .build()
    }

    private fun notifyNow() {
        try {
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .notify(NOTIF_ID, buildNotif())
        } catch (ignored: Exception) {}
    }

    companion object {
        const val ACTION_START = "io.github.jinzechen.museisland.RECORD_START"
        const val ACTION_STOP = "io.github.jinzechen.museisland.RECORD_STOP"
        private const val CHANNEL = "island-screen-record"
        private const val NOTIF_ID = 73173
    }
}
