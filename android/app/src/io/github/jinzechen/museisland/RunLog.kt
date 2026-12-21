package io.github.jinzechen.museisland

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.util.Log
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * 整个助手的运行日志（ ，见 长按页/送达与日志/4-工程实施报告 第一段）。
 *
 * 之前 235 处日志全只进 logcat，2 MiB 环形缓冲几分钟就滚掉，出事只能靠用户
 * 口述和文案反推。这个日志器把「你点了什么、我当时什么状态、之后变成什么、
 * 哪一步没响应」落到自家私有目录，用户能自己翻（LogViewerActivity）、能一键
 * 系统分享到会话。logcat 照常打一份给装机调试，行为不回退。
 *
 * 对外就三件事，签名定死，其余三块都这么调：
 *   RunLog.init(ctx)            // IslandApp.onCreate 调，幂等
 *   RunLog.i("通话", "人话 | 字段=值")
 *   RunLog.w("送达", "失败/排队/超时的人话 | 字段=值")
 * cat 用十二类中文短名：唤醒/岛/通话/网页/上传/笔圈/分析/送达/按钮/控件树/崩溃/系统。
 * 字符串透传，日志器不校验类别，写错类别也不会丢行。
 *
 * 性能红线（通话时 CPU 已经很紧，日志不许添乱）：
 *  - 调用点只拼一行塞有界队列（512 行），主线程零磁盘 IO、零正则；
 *  - 脱敏、格式化、写盘全在一条低优先级后台线程，攒批写（32 行/500ms 先到先写），
 *    不每行 fsync，普通写只 flush 到系统缓存；
 *  - 队列满了丢最旧的信息行保警告，并留一行「丢了 N 行」；绝不反压通话音频；
 *  - 只有崩溃、导出分享、显式 flushSync 三个时刻才同步落盘。
 *
 * 隐私红线，脱敏在这里内部兜底，不靠调用点自觉：
 *  密码、验证码、token、cookie、长串疑似凭据、网址查询串、手机号一律打码，
 *  超长行截断。但脱敏只是兜底——调用点本来就不许传正文、屏幕文字、字幕、
 *  文件名，只传标签、长度、数字和枚举（字幕那条线一直是这么做的，照它来）。
 *
 * 存储：filesDir/logs/run-YYYY-MM-DD.log，按天分文件，单文件 2MB 轮转，
 * 保留 7 天且总量 16MB 封顶；崩溃文件 crash-*.log 钉住不参与轮转，
 * 直到用户在日志页手动清空。别的 App 读不到私有目录，分享经 LogFileProvider
 * 给只读 uri。
 */
object RunLog {
    private const val TAG = "IslandRunLog"
    private const val QUEUE_CAP = 512
    private const val BATCH_LINES = 32
    private const val BATCH_MS = 500L
    private const val FILE_CAP = 2L * 1024 * 1024
    private const val TOTAL_CAP = 16L * 1024 * 1024
    private const val KEEP_DAYS = 7L
    private const val LINE_CAP = 700          // 超过就截断：正文/长串不该进日志
    private const val TAIL_KEEP = 60          // 崩溃文件里带崩前最后几行

    /** 队列里的一行。at 是事发时刻，不是写盘时刻，批写不会把时序抹平。 */
    private class Row(val at: Long, val mono: Long, val warn: Boolean,
                      val cat: String, val text: String)

    private val queue = ArrayBlockingQueue<Row>(QUEUE_CAP)
    @Volatile private var dir: File? = null
    @Volatile private var appCtx: Context? = null
    @Volatile private var started = false
    @Volatile private var dropped = 0L
    @Volatile private var crashHandlerOn = false

    /** 上次崩溃的一句话（本次启动查到的），没崩过就是空。日志页入口留标记用。 */
    @Volatile var lastCrashText: String = ""
        private set

    // 写盘状态只被写线程和 flushSync/崩溃碰，一把锁串起来
    private val fileLock = Any()
    private var writer: BufferedWriter? = null
    private var writerDay = ""
    private var writerFile: File? = null
    private var writerBytes = 0L
    private val tail = ArrayDeque<String>()   // 已脱敏的最近几行，崩溃时附上
    private var droppedReported = 0L

    // ---- 对外 API（定死） ----

    fun init(ctx: Context) {
        if (started) return
        synchronized(fileLock) { if (started) return; started = true }
        val app = ctx.applicationContext
        appCtx = app
        val d = File(app.filesDir, "logs")
        try { d.mkdirs() } catch (ignored: Exception) {}
        dir = d
        installCrashHandler()
        val t = Thread({ writeLoop() }, "museisland-runlog")
        t.isDaemon = true
        t.priority = Thread.MIN_PRIORITY + 1   // 通话音频优先，日志永远让路
        t.start()
        // 启动第一行在写线程外拼好再入队：版本号、冷启、上次怎么没的。
        // ApplicationExitInfo 和包信息都可能慢，挪到后台拼，不拖 onCreate。
        val boot = Thread({
            try { bootLines(app) } catch (e: Exception) { Log.w(TAG, "boot lines", e) }
            try { rotate() } catch (ignored: Exception) {}
        }, "museisland-runlog-boot")
        boot.isDaemon = true
        boot.start()
    }

    fun i(cat: String, text: String) = offer(false, cat, text)

    fun w(cat: String, text: String) = offer(true, cat, text)

    private fun offer(warn: Boolean, cat: String, text: String) {
        val row = Row(System.currentTimeMillis(), SystemClock.elapsedRealtime(),
            warn, cat, text)
        if (!queue.offer(row)) {
            if (warn) {
                // 满了也保警告：挤掉最旧的一行。信息行就直接丢，计数留痕。
                queue.poll(); dropped++
                if (!queue.offer(row)) dropped++
            } else dropped++
        }
        // logcat 照旧打一份（装机调试），但脱敏前不打原文长串的风险在调用点，
        // 这里至少把超长行截住，免得 logcat 里躺着整段东西。
        if (warn) Log.w(TAG, cat + " " + text.take(300))
        else Log.i(TAG, cat + " " + text.take(300))
    }

    // ---- 日志页/导出用的（其余三块不用管） ----

    fun logDir(ctx: Context): File {
        dir?.let { return it }
        val d = File(ctx.applicationContext.filesDir, "logs")
        try { d.mkdirs() } catch (ignored: Exception) {}
        return d
    }

    /** 把队列里还没写的行同步写完。分享/翻页前调，免得刚发生的事不在包里。 */
    fun flushSync() {
        synchronized(fileLock) {
            val rows = ArrayList<Row>()
            queue.drainTo(rows)
            writeRows(rows)
            try { writer?.flush() } catch (ignored: Exception) {}
        }
    }

    /** 清空全部日志（用户在日志页点的，崩溃文件一起清）。写线程下次写会自动重开。 */
    fun clear(ctx: Context) {
        synchronized(fileLock) {
            closeWriter()
            logDir(ctx).listFiles()?.forEach { try { it.delete() } catch (ignored: Exception) {} }
            tail.clear(); lastCrashText = ""
        }
        i("系统", "你把日志清空了，从这里重新记")
    }

    // ---- 写线程 ----

    private fun writeLoop() {
        val rows = ArrayList<Row>(BATCH_LINES)
        while (true) {
            try {
                rows.clear()
                val first = queue.poll(BATCH_MS, TimeUnit.MILLISECONDS) ?: continue
                rows.add(first)
                // 攒一批：有现成的就一起带走，不为凑数多等
                queue.drainTo(rows, BATCH_LINES - 1)
                synchronized(fileLock) { writeRows(rows) }
            } catch (e: InterruptedException) {
                return
            } catch (e: Exception) {
                Log.w(TAG, "write loop", e)
                try { Thread.sleep(1000) } catch (ignored: Exception) {}
            }
        }
    }

    /** 调用方必须持 fileLock。 */
    private fun writeRows(rows: List<Row>) {
        if (rows.isEmpty()) return
        val d = dir ?: return
        try {
            val day = dayFmt.format(Date(rows[0].at))
            if (writer == null || day != writerDay || writerBytes > FILE_CAP) {
                closeWriter()
                if (writerBytes > FILE_CAP && writerFile != null) {
                    // 单文件超限：改名让位，同日继续写新文件，轮转清理会收旧的
                    val f = writerFile!!
                    val stamp = SimpleDateFormat("HHmmss", Locale.US).format(Date())
                    try { f.renameTo(File(d, f.nameWithoutExtension + "-" + stamp + ".log")) }
                    catch (ignored: Exception) {}
                }
                val f = File(d, "run-" + day + ".log")
                writerFile = f; writerDay = day
                writerBytes = if (f.exists()) f.length() else 0L
                writer = BufferedWriter(OutputStreamWriter(FileOutputStream(f, true), "UTF-8"), 16384)
            }
            val wtr = writer ?: return
            if (dropped > droppedReported) {
                val n = dropped - droppedReported
                droppedReported = dropped
                val line = format(Row(System.currentTimeMillis(),
                    SystemClock.elapsedRealtime(), true, "系统",
                    "日志队列满了，丢了 " + n + " 行（通话优先，日志让路）"))
                wtr.write(line); wtr.newLine(); writerBytes += line.length + 1
            }
            for (r in rows) {
                val line = format(r)
                wtr.write(line); wtr.newLine()
                writerBytes += line.toByteArray(Charsets.UTF_8).size + 1
                tail.addLast(line)
                while (tail.size > TAIL_KEEP) tail.removeFirst()
            }
            wtr.flush()   // 只到系统缓存，不 fsync；进程被杀日志还在，整机断电才可能少最后几行
        } catch (e: Exception) {
            Log.w(TAG, "write rows", e)
            closeWriter()
        }
    }

    private fun closeWriter() {
        try { writer?.flush(); writer?.close() } catch (ignored: Exception) {}
        writer = null
    }

    // SimpleDateFormat 不是线程安全的：只在 fileLock 里用，崩溃路径也持锁
    private val dayFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
    private val timeFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)

    /** 一行一条：墙钟时间 + 单调时间（对帧和耗时用，墙钟会被校时拨动）+ 级别 + 类别 + 人话。 */
    private fun format(r: Row): String =
        timeFmt.format(Date(r.at)) + " +" + r.mono +
            (if (r.warn) " 警告 " else " 信息 ") + r.cat + " | " + redact(r.text)

    // ---- 脱敏兜底 ----

    private val rxUrlQuery = Regex("""(https?://[^\s?'"）)]+)\?[^\s'"）)]*""")
    private val rxKv = Regex(
        """(?i)(token|cookie|password|passwd|pwd|secret|authorization|api[_-]?key|access[_-]?token|refresh[_-]?token|sessionid|session|验证码|密码|口令)(\s*[:=：]\s*)\S+""")
    private val rxBearer = Regex("""(?i)bearer\s+\S+""")
    private val rxJwt = Regex("""eyJ[A-Za-z0-9_\-]{8,}\.[A-Za-z0-9_\-]{4,}(\.[A-Za-z0-9_\-]*)?""")
    private val rxCode = Regex("""(验证码|校验码|otp|code)(\D{0,4})(\d{4,8})\b""", RegexOption.IGNORE_CASE)
    private val rxPhone = Regex("""(?<!\d)1[3-9]\d{9}(?!\d)""")
    private val rxIdCard = Regex("""(?<!\d)\d{17}[\dXx](?!\d)""")
    private val rxLong = Regex("""[A-Za-z0-9+/=_\-]{40,}""")
    private val rxHex = Regex("""\b[0-9a-fA-F]{32,}\b""")

    /**
     * 脱敏：凭据形状一律打码，超长截断。宁可错杀一行机器细目，
     * 不放过一个 token——日志是要一键发到会话里的。
     */
    fun redact(raw: String): String {
        var s = raw.replace('\n', ' ').replace('\r', ' ')
        if (s.length > LINE_CAP) s = s.substring(0, LINE_CAP) + "…（超长截断，原 " + raw.length + " 字）"
        s = rxUrlQuery.replace(s) { it.groupValues[1] + "?***" }
        s = rxBearer.replace(s, "Bearer ***")
        s = rxJwt.replace(s, "***jwt***")
        s = rxKv.replace(s) { it.groupValues[1] + it.groupValues[2] + "***" }
        s = rxCode.replace(s) { it.groupValues[1] + it.groupValues[2] + "***" }
        s = rxIdCard.replace(s, "***证件号***")
        s = rxPhone.replace(s, "***手机号***")
        s = rxHex.replace(s) { "***hex" + it.value.length + "***" }
        s = rxLong.replace(s) {
            // 长的纯路径/类名段不像凭据（全小写带连字符）也一起打码没损失，
            // 但 probe 的选择器类名会被误伤，所以只打「大小写数字混杂」或带 +/= 的
            val v = it.value
            val mixed = v.any { c -> c.isUpperCase() } && v.any { c -> c.isDigit() }
            if (mixed || v.contains('+') || v.contains('=') || v.contains('/'))
                "***长串" + v.length + "***" else v
        }
        return s
    }

    // ---- 轮转 ----

    private fun rotate() {
        val d = dir ?: return
        val files = d.listFiles()?.filter { it.name.startsWith("run-") } ?: return
        val now = System.currentTimeMillis()
        var alive = files.filter {
            val old = now - it.lastModified() > KEEP_DAYS * 24 * 3600 * 1000
            if (old && it != writerFile) { try { it.delete() } catch (ignored: Exception) {}; false }
            else true
        }.sortedBy { it.lastModified() }
        var total = alive.sumOf { it.length() }
        for (f in alive) {
            if (total <= TOTAL_CAP) break
            if (f == writerFile) continue
            total -= f.length()
            try { f.delete() } catch (ignored: Exception) {}
        }
        alive = alive.filter { it.exists() }
        // 崩溃文件钉住不轮转，但也别无限攒：留最近 5 份
        val crashes = d.listFiles()?.filter { it.name.startsWith("crash-") }
            ?.sortedByDescending { it.lastModified() } ?: emptyList()
        crashes.drop(5).forEach { try { it.delete() } catch (ignored: Exception) {} }
    }

    // ---- 启动第一行 + 上次怎么没的 ----

    private fun bootLines(app: Context) {
        var ver = "?"
        var apkInfo = ""
        try {
            val pi = app.packageManager.getPackageInfo(app.packageName, 0)
            val code = if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode else pi.versionCode.toLong()
            ver = (pi.versionName ?: "?") + " (" + code + ")"
            // 版本号现在写死在 manifest 里，构建自动递增之前靠包大小+装机时间认包
            val apk = File(app.applicationInfo.sourceDir)
            apkInfo = " 包=" + apk.length() + "B 装机=" +
                SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date(pi.lastUpdateTime))
        } catch (ignored: Exception) {}
        // 未读崩溃：崩溃处理器留的标记，读完就撤，人话留给日志页
        var crashNote = ""
        try {
            val mark = File(dir, "crash-pending.txt")
            if (mark.exists()) {
                crashNote = mark.readText().trim().take(300)
                lastCrashText = crashNote
                mark.delete()
            }
        } catch (ignored: Exception) {}
        i("系统", "Muse Island 进程起来了，版本 " + ver + "，" + Build.MANUFACTURER + " " +
            Build.MODEL + "，Android " + Build.VERSION.RELEASE + apkInfo +
            " | pid=" + android.os.Process.myPid() +
            " 开机后=" + (SystemClock.elapsedRealtime() / 60000) + "分钟")
        if (crashNote.isNotEmpty())
            w("崩溃", "上次是崩掉的：" + crashNote + "（堆栈在日志页的崩溃文件里，发日志时会一起带上）")
        exitReasonLine(app)?.let { i("系统", it) }
    }

    /** ApplicationExitInfo（API 30+）：系统记的上次进程怎么没的，比猜强。 */
    private fun exitReasonLine(app: Context): String? {
        if (Build.VERSION.SDK_INT < 30) return null
        return try {
            val am = app.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
            val list = am.getHistoricalProcessExitReasons(app.packageName, 0, 1)
            val e = list.firstOrNull() ?: return null
            val agoMin = (System.currentTimeMillis() - e.timestamp) / 60000
            val why = when (e.reason) {
                android.app.ApplicationExitInfo.REASON_CRASH -> "崩溃"
                android.app.ApplicationExitInfo.REASON_CRASH_NATIVE -> "原生层崩溃"
                android.app.ApplicationExitInfo.REASON_ANR -> "卡死被系统杀（ANR）"
                android.app.ApplicationExitInfo.REASON_LOW_MEMORY -> "内存不够被系统回收"
                android.app.ApplicationExitInfo.REASON_SIGNALED -> "被信号杀掉"
                android.app.ApplicationExitInfo.REASON_USER_REQUESTED -> "你手动停的"
                android.app.ApplicationExitInfo.REASON_USER_STOPPED -> "你手动停的"
                android.app.ApplicationExitInfo.REASON_EXIT_SELF -> "自己退的"
                android.app.ApplicationExitInfo.REASON_PACKAGE_UPDATED -> "装新包换的"
                android.app.ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "权限变了被重启"
                android.app.ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "太吃资源被系统杀"
                android.app.ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "初始化失败"
                android.app.ApplicationExitInfo.REASON_FREEZER -> "被冻结后杀掉"
                else -> "原因码 " + e.reason
            }
            "上次进程是" + why + "，距现在约 " + agoMin + " 分钟" +
                (if (e.description.isNullOrEmpty()) "" else " | 系统说明=" + e.description!!.take(120))
        } catch (ex: Exception) { null }
    }

    // ---- 崩溃捕获 ----

    /**
     * 全局未捕获异常处理器，链式安装：崩前同步写最后一批加堆栈，
     * 再交还原处理器（系统该怎么处理还怎么处理，不吞崩溃、不假装没事）。
     * 堆栈只记类名、方法、行号，异常消息过脱敏。
     */
    private fun installCrashHandler() {
        if (crashHandlerOn) return
        crashHandlerOn = true
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, e ->
            try { writeCrash(thread, e) } catch (ignored: Throwable) {}
            if (prev != null) prev.uncaughtException(thread, e)
            else {
                android.os.Process.killProcess(android.os.Process.myPid())
                System.exit(10)
            }
        }
    }

    private fun writeCrash(thread: Thread, e: Throwable) {
        val d = dir ?: return
        val now = System.currentTimeMillis()
        val head = e.javaClass.name + "：" + redact((e.message ?: "没消息").take(200)) +
            "（线程 " + thread.name + "）"
        synchronized(fileLock) {
            // 先把队列里的行写完，崩前最后几步不能丢
            val rows = ArrayList<Row>()
            queue.drainTo(rows)
            rows.add(Row(now, SystemClock.elapsedRealtime(), true, "崩溃", "崩了：" + head))
            writeRows(rows)
            try { writer?.flush() } catch (ignored: Exception) {}
            val stamp = SimpleDateFormat("yyyy-MM-dd-HHmmss", Locale.US).format(Date(now))
            val f = File(d, "crash-" + stamp + ".log")
            val sb = StringBuilder()
            sb.append("Muse Island 崩溃记录 ").append(timeFmt.format(Date(now))).append('\n')
            sb.append(head).append("\n\n堆栈（只记类名、方法、行号）：\n")
            var cur: Throwable? = e
            var depth = 0
            while (cur != null && depth < 4) {
                if (depth > 0) sb.append("起因：").append(cur.javaClass.name)
                    .append("：").append(redact((cur.message ?: "").take(200))).append('\n')
                cur.stackTrace.take(40).forEach { el ->
                    sb.append("  ").append(el.className).append('.').append(el.methodName)
                        .append(" (").append(el.fileName ?: "?").append(':')
                        .append(el.lineNumber).append(")\n")
                }
                cur = cur.cause; depth++
            }
            sb.append("\n崩前最后 ").append(tail.size).append(" 行日志：\n")
            tail.forEach { sb.append(it).append('\n') }
            FileOutputStream(f).use { it.write(sb.toString().toByteArray(Charsets.UTF_8)); it.fd.sync() }
            // 标记给下次启动读：第一行就说清上次是崩的
            File(d, "crash-pending.txt").writeText(
                timeFmt.format(Date(now)) + " " + head)
        }
    }
}
