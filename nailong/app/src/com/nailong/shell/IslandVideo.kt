package com.nailong.shell

import android.content.Context
import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.SurfaceTexture
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewOutlineProvider
import java.io.File
import java.security.MessageDigest

/**
 * 岛形象本地播放（2026-12-21 素材实抓后按抓包工程实施报告落地）。
 *
 * 官方素材就五条 H.264 MP4 循环（480×480 四条 + 通话 448×768，清单见
 * 动画素材/清单.md），无音频轨、黑底无透明（2026-12-21 抓到官方 url_dark 整套，通话条 7.36s）。岛从此只播本地原文件，
 * 官方页面只供状态文字；截图/canvas 编码/base64 过桥/逐像素换底整条砍掉。
 *
 * 播放器选型：系统 MediaPlayer（底下 MediaCodec 硬解）+ TextureView。
 * - Media3/ExoPlayer 是榜样但要一串 AAR 依赖，这个工程手工构建没 Gradle，
 *   为五条本地小视频引全套不划算；它在本地文件上走的也是 MediaCodec。
 * - 直接写 MediaCodec（Grafika 那套）要自己管 extractor/缓冲/时钟，
 *   MediaPlayer 把这些都包好了，无音频轨时时钟就是视频本身。
 * - SurfaceView 合成更省，但它是独立图层、裁不了圆；岛槽是圆裁，
 *   TextureView 走 GPU 合成进视图树，clipToOutline 圆裁带抗锯齿。
 *   48dp 小窗的 GPU 开销可以忽略，解码在硬解芯片上，CPU 几乎不花。
 *
 * 通话口型收官段接了下行电平（第一档）：右槽出声才动、停顿停在闭嘴
 * 处、电平不新鲜停住，旧定案「固定循环不是音量驱动」被用户推翻了。
 * 素材本身没画说话的嘴（探针逐帧量过，184 帧只有 48–79 张嘴），这档
 * 是动不动由真声音决定，不冒充嘴跟字走。熄屏/隐藏就暂停，硬解不空转。
 */
/**
 * 素材表。五条官方的 sha256 一字不动——它一个字段干两件事（验随包素材、
 * clipBySha 认官网页面正在播哪条），动它两个方向都坏。
 *
 * CALL_GLANCE 是对视爆笑的新素材，单独条目、只有岛右槽用（04 接口报告
 * 第 3 节）。不原地替换 call.mp4，因为 CALL 不是岛独占：长按页和
 * TalkActivity 的 220dp 大图通话中也播它、没开口型门，接缝鬼影和
 * 嘴形变化在 48dp 圆里藏得住，上大图就露馅了。单独条目还顺手避开
 * 缓存坑：ensure() 遍历 values()，新文件手机上根本没有，必然真拷贝，
 * 不存在「已有同哈希旧文件就跳过、一声不吭播旧的」。lightSha 给空串
 * 安全，clipBySha 对空入参先返回 null，官网也永远不会报上新素材的
 * 哈希，它进不了身份识别的路。clipOf 的状态词规则里也不许有它。
 */
enum class AvatarClip(val file: String, val sha256: String, val lightSha: String) {
    IDLE("idle.mp4", "acd2774cc14de4b9fe2d6defc493967287521a9256f2191d01a4d4e35d2b2676", "69cc2d6f3e476dff5ca1f9fcc8077b4b845dd94e223c2de13edecd717cf877f2"),
    WORK("work.mp4", "d12fd2ae7777769a4377df5507be8b352e9d7c275b590dadd46162d716258c0a", "8afc13e031c2b6336827cd984eb379ec6f7314aa7b5aec0607f9c403fa98ea66"),
    THINK("think.mp4", "5eb5d8615f2b99256ad0999328cc7ae83dd5c897a4bc0eeb70a25fa0f4bbb270", "0877fefa857183caff003066574a549bf9ece9a122938d3da3ca21e888ed916c"),
    CONNECT("connect.mp4", "a3659c95963e48dfc6e95ed24e044021be67e8f6f7b9b40964495f9143579a73", "244571adf9bd516f0fb1a7189cdca3fc640c3d0f0fd95a0ee82a17307d32886d"),
    CALL("call.mp4", "d5e9e4097a0301a50d61b2843429653f186178b26a76e8ef233a7b4ed4c6e40d", "a031862b25da5f3fc16a05d9f9b55143c33c946eea628c69bb2e0221cb79f83a"),
    // 镜像 idle 转头段拼进原 call：184 帧 7.36s、张嘴段 f48–79 没动，
    // 明确朝左 4360–5240ms（成片逐帧重测，见 对视爆笑/素材/右槽朝左素材-记录.md）
    CALL_GLANCE("call-glance.mp4", "15910db2454a7cb521099e44a152cad5f48ee5eadab0358bd221563b3bbd2f06", ""),
}

object AvatarAssets {
    private const val TAG = "NailongAvatar"

    /**
     * 状态词 → 素材映射表（唯一要改的地方）。
     * 证实过的：通话（call-avatar 标签）、干活（与默认 hatch_working 同构图）。
     * 按画面先上、没证实的：抱光球=思考、举手=连接/招呼（默认版 hatch_connecting
     * 也是挥手，构图对得上）。听/说没有单独素材，左槽用站立，通话形象在右槽。
     * 未知任务词默认干活（实施报告第 8 项），状态文字本身原样上岛、不改写。
     * AnimInventory 还在跑，装机后它记的运行时切换能把这张表定案，错了改这里一行。
     */
    private val RULES: List<Pair<Array<String>, AvatarClip>> = listOf(
        arrayOf("连接", "接通", "重连", "上线", "欢迎", "打招呼") to AvatarClip.CONNECT,
        arrayOf("思考", "分析中", "想一想") to AvatarClip.THINK,
        arrayOf("空闲", "暂停", "待命", "就绪", "听", "说话", "外放") to AvatarClip.IDLE,
    )

    /** 空状态返回 null：死页/加载中岛停在最后真素材，不跳兜底。 */
    fun clipOf(status: String?): AvatarClip? {
        val s = status?.trim() ?: return null
        if (s.isEmpty()) return null
        if (s == "Muse" || s == "奶龙") return AvatarClip.IDLE
        for ((words, clip) in RULES) for (w in words) if (s.contains(w)) return clip
        return AvatarClip.WORK
    }

    @Volatile private var ready = false
    private val waiters = ArrayList<() -> Unit>()

    /**
     * 随包预置素材首次启动校验后落私有目录（实施报告第 6 项）：
     * 按 SHA-256 验，私有目录已有同哈希文件就直接用，官方以后换素材
     * 补抓进同一目录即可，包内运行时不会两份对不上。后台线程跑，1.6MB。
     */
    fun ensure(ctx: Context, done: () -> Unit) {
        if (ready) { done(); return }
        synchronized(waiters) {
            val first = waiters.isEmpty()
            waiters.add(done)
            if (!first) return
        }
        Thread({
            try {
                val dir = File(ctx.filesDir, "avatar-assets").apply { mkdirs() }
                for (clip in AvatarClip.values()) {
                    val f = File(dir, clip.file)
                    if (f.exists() && sha256(f) == clip.sha256) continue
                    ctx.assets.open("avatar/" + clip.file).use { input ->
                        f.outputStream().use { input.copyTo(it) }
                    }
                    val h = sha256(f)
                    if (h != clip.sha256) Log.w(TAG, "asset hash mismatch " + clip.file)
                    else Log.i(TAG, "asset installed " + clip.file + " sha=" + h.take(8))
                }
                // 索引留档：状态类别/文件/哈希，补抓和验收都对这份
                File(dir, "index.json").writeText(
                    AvatarClip.values().joinToString(",", "[", "]") {
                        "{\"clip\":\"" + it.name.lowercase() + "\",\"file\":\"" + it.file +
                            "\",\"sha256\":\"" + it.sha256 + "\"}"
                    })
                Log.i(TAG, "avatar assets ready in " + dir)
            } catch (e: Exception) { Log.e(TAG, "asset install", e) }
            ready = true
            val cbs = synchronized(waiters) { val c = ArrayList(waiters); waiters.clear(); c }
            Handler(Looper.getMainLooper()).post { for (c in cbs) c() }
        }, "nailong-avatar-assets").apply { priority = Thread.MIN_PRIORITY + 1 }.start()
    }

    /** 页面当前在播哪条就播哪条:页面对视频字节算 SHA-256 报上来,这里对素材表。
     *  2026-12-21 用户:动画没有和官网一样。状态词猜映射到此为止,身份跟页面走。 */
    fun clipBySha(sha: String?): AvatarClip? {
        if (sha.isNullOrEmpty()) return null
        return AvatarClip.values().firstOrNull { it.sha256 == sha || it.lightSha == sha }
    }

    fun file(ctx: Context, clip: AvatarClip): File =
        File(File(ctx.filesDir, "avatar-assets"), clip.file)

    private fun sha256(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) { val n = input.read(buf); if (n <= 0) break; md.update(buf, 0, n) }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}

/**
 * 一个岛槽：TextureView 圆裁 + MediaPlayer 硬解循环。
 * 同一条素材重复 setClip 直接忽略，循环相位连续，状态文字小变化不重启。
 * 切换时 TextureView 留着上一帧到新素材首帧到，不闪黑。
 */
class AvatarVideoView(ctx: Context) : TextureView(ctx), TextureView.SurfaceTextureListener {
    private var player: MediaPlayer? = null
    private var surface: Surface? = null
    private var want: AvatarClip? = null
    private var playing: AvatarClip? = null
    private var active = true
    private var prepared = false
    // 口型门（只给岛右槽通话形象开）：下行真电平判说话，逻辑在 LipSyncGate
    private var voiceGated = false
    private var finishGlance = false   // 沉默落在转头段：看完这一眼再停
    private val lipGate = LipSyncGate()
    private val lipHandler = Handler(Looper.getMainLooper())
    private var lipLogged = ""
    private val lipTick = object : Runnable {
        override fun run() {
            applyLipGate()
            if (voiceGated) lipHandler.postDelayed(this, 45)
        }
    }

    /**
     * 开口型驱动：45ms 看一次下行电平（桥是 33ms 一包，这个节奏够跟，
     * 又不至于为一只小岛烧主线程）。暂停听、没在通话、电平不新鲜，
     * 门都判没在说，形象停在闭嘴处——绝不回退假循环冒充同步。
     */
    fun setVoiceGated(on: Boolean) {
        if (voiceGated == on) return
        voiceGated = on
        lipHandler.removeCallbacks(lipTick)
        lipGate.reset(); finishGlance = false
        if (on) lipHandler.post(lipTick)
    }

    private fun applyLipGate() {
        val p = player ?: return
        if (!prepared || !active) return
        val now = System.currentTimeMillis()
        val speaking = lipGate.update(now, AudioLevels.remoteRms,
            AudioLevels.fresh(now), FocusNotif.inCallNow && !NailongPhase.holdOn)
        try {
            val pos = p.currentPosition
            if (speaking) {
                finishGlance = false   // 又出声了，转头段交给正常播放
                if (!p.isPlaying) {
                    p.start()
                    lipLog("下行出声，岛上奶龙开始动 | remote=" +
                        String.format(java.util.Locale.US, "%.3f", AudioLevels.remoteRms))
                }
            } else if (CallMouth.inGlance(pos)) {
                // 看完这一眼再停（对视爆笑新素材，记录第 3 节）：沉默落在
                // 3760–5600ms 时不原地冻住，不然奶龙会冻在朝左姿势、甚至
                // f99 闭着眼上，冻多久取决于沉默多久，左槽每 5 秒转过来
                // 都能跟一只冻住的奶龙「对视」。让它播到正前再停，嘴全程
                // 闭着，画面是「说完话扭头看了同伴一眼又转回来」。熄屏把
                // 它暂停在转头中间、回来还是沉默时也走这条：接着看完，
                // 不留在原地。最坏沉默后多动 1.8 秒，典型不到 0.9 秒
                if (!finishGlance) {
                    finishGlance = true
                    lipLog("下行停在转头段，看完这一眼再停 | 位置=" + pos + "ms")
                }
                if (!p.isPlaying) p.start()
            } else if (p.isPlaying) {
                finishGlance = false
                // 正张着嘴就先跳到闭嘴点再停（探针数字：48–79 帧张嘴，
                // 新素材张嘴段没动，常量照用），已经闭着原地停，不跳帧
                CallMouth.closedSeek(pos)?.let { p.seekTo(it) }
                p.pause()
                lipLog("下行停了，岛上奶龙停在闭嘴处 | 位置=" + pos + "ms 新鲜=" +
                    AudioLevels.fresh(now) + " 通话=" + FocusNotif.inCallNow)
            } else finishGlance = false
        } catch (e: Exception) { Log.w(TAG, "lip gate", e) }
    }

    private fun lipLog(msg: String) {
        val key = msg.substringBefore(" |")
        if (key == lipLogged) return   // 只记翻转，不刷屏
        lipLogged = key
        RunLog.i("通话", msg)
    }

    /**
     * 对视判定读的真状态：播放器真在播哪条（不是 want，切换途中 want
     * 已经是下一条了）、真位置、真在不在动。没备好/出错就报空槽，
     * 判定那边空槽永远不对视，不拿意图冒充画面。
     */
    fun gazeSample(): GazeSample {
        val p = player
        val clip = playing
        if (p == null || clip == null || !prepared) return GazeSample(null, 0, false)
        return try {
            GazeSample(when (clip) {
                AvatarClip.IDLE -> GazeClip.IDLE; AvatarClip.WORK -> GazeClip.WORK
                AvatarClip.THINK -> GazeClip.THINK; AvatarClip.CONNECT -> GazeClip.CONNECT
                AvatarClip.CALL -> GazeClip.CALL
                AvatarClip.CALL_GLANCE -> GazeClip.CALL_GLANCE
            }, p.currentPosition, p.isPlaying)
        } catch (e: Exception) { GazeSample(null, 0, false) }
    }

    init {
        isOpaque = true // v41 绿屏花屏:透明 TextureView+YUV 硬解在小窗合成出绿帧;不透明+固定 buffer 尺寸
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(v: View, o: Outline) { o.setOval(0, 0, v.width, v.height) }
        }
        clipToOutline = true // 官方同款圆裁，不做背景替换（白边就是那么来的）
        surfaceTextureListener = this
    }

    @Volatile var phaseMs = 0
    fun setClip(clip: AvatarClip?, phase: Int = 0) {
        if (clip == null || clip == want) return
        want = clip; phaseMs = phase
        if (surface != null) startClip(clip)
    }

    /** 熄屏/隐藏暂停，回来续播；由岛 update 的兜底 tick 顺带驱动，不加定时器。 */
    fun setActive(on: Boolean) {
        if (active == on) return
        active = on
        val p = player ?: return
        try {
            if (!on) { if (p.isPlaying) p.pause() }
            else if (prepared && !p.isPlaying && !voiceGated) p.start()
            // 口型门开着时回来不自己播，下一次 tick 按真电平决定
        } catch (e: Exception) { Log.w(TAG, "active " + on, e) }
    }

    private fun startClip(clip: AvatarClip) {
        val surf = surface ?: return
        AvatarAssets.ensure(context) {
            if (want != clip || surface == null) return@ensure // 等素材期间状态又变了
            try {
                player?.release()
                prepared = false
                val p = MediaPlayer()
                player = p
                p.setSurface(surf)
                p.setVolume(0f, 0f) // 素材无音频轨，保险起见也不碰音频路由
                p.isLooping = true
                p.setOnPreparedListener {
                    prepared = true
                    playing = clip
                    applyCrop(it.videoWidth, it.videoHeight)
                    // 相位对页面:页面切素材从0播,轮询抓到时currentTime就是已播时长
                    try { if (phaseMs in 1 until it.duration) it.seekTo(phaseMs) } catch (e: Exception) {}
                    if (voiceGated) {
                        // 还没出声就停在闭嘴帧，不先循环起来装在说话
                        try { it.seekTo(CallMouth.INITIAL_MS) } catch (e: Exception) {}
                        applyLipGate()
                    } else if (active) it.start()
                    Log.i(TAG, "clip " + clip + " " + it.videoWidth + "x" + it.videoHeight + " looping")
                }
                p.setOnErrorListener { _, what, extra ->
                    Log.w(TAG, "player error clip=" + clip + " what=" + what + " extra=" + extra)
                    playing = null; prepared = false
                    true // 不重试轰炸；下次状态变化自然重建
                }
                p.setDataSource(AvatarAssets.file(context, clip).absolutePath)
                p.prepareAsync()
            } catch (e: Exception) { Log.e(TAG, "start " + clip, e) }
        }
    }

    /**
     * 等比填满方槽（center crop）：480 方素材正好填满不用裁；
     * 通话 448×768 裁方，纵向取 25% 处，和旧截图链同构图，头不贴顶。
     */
    private fun applyCrop(vw: Int, vh: Int) {
        if (vw <= 0 || vh <= 0 || width <= 0 || height <= 0) return
        val m = Matrix()
        val viewRatio = width.toFloat() / height
        val videoRatio = vw.toFloat() / vh
        if (videoRatio > viewRatio) {
            val sx = videoRatio / viewRatio
            m.setScale(sx, 1f, width / 2f, height / 2f)
        } else if (videoRatio < viewRatio) {
            val sy = viewRatio / videoRatio
            m.setScale(1f, sy)
            m.postTranslate(0f, -(sy - 1f) * height * 0.25f)
        }
        setTransform(m)
    }

    override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
        if (w > 0 && h > 0) st.setDefaultBufferSize(w, h)
        surface = Surface(st)
        want?.let { startClip(it) }
    }

    override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {
        if (w > 0 && h > 0) st.setDefaultBufferSize(w, h)
        player?.let { if (prepared) applyCrop(it.videoWidth, it.videoHeight) }
    }

    override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
        release()
        return true
    }

    override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}

    fun release() {
        lipHandler.removeCallbacks(lipTick)
        try { player?.release() } catch (ignored: Exception) {}
        player = null; prepared = false; playing = null
        surface?.release(); surface = null
    }

    companion object { private const val TAG = "NailongAvatar" }
}
