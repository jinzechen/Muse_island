package io.github.jinzechen.museisland

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SurfaceTexture
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageView
import java.io.File
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * 内置默认图案：Canvas 现画的中性图形，不引用任何角色、商标或现成素材。
 *
 * 画面是一座小岛的抽象样子 —— 深色圆里浮着一颗浅色胶囊，胶囊里三根声波条，
 * 一颗黄色轨道点绕着它走。状态只改节奏：空闲慢慢呼吸，干活声波条跳得快，
 * 思考轨道点转圈，通话声波条跟着说话的节奏起伏。没选图案、抓包还没抓到、
 * 本地图坏了，岛上都是它，所以它必须在 48dp 小槽里也一眼认得出。
 */
object DefaultArtwork {
    private val bg = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFF2F2F7.toInt() }
    private val bar = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF17171C.toInt(); strokeCap = Paint.Cap.ROUND
    }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFD60A.toInt() }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x33FFFFFF; style = Paint.Style.STROKE
    }
    private val water = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x66FFFFFF; style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND
    }

    fun draw(c: Canvas, w: Float, h: Float, timeMs: Long, clip: AvatarClip) {
        if (w <= 0f || h <= 0f) return
        val t = timeMs / 1000.0
        val cx = w / 2f
        val cy = h / 2f
        val r = minOf(w, h) / 2f
        bg.shader = RadialGradient(cx, cy - r * 0.35f, r * 1.25f,
            0xFF26262E.toInt(), 0xFF101014.toInt(), Shader.TileMode.CLAMP)
        c.drawCircle(cx, cy, r, bg)
        bg.shader = null

        // 轨道：思考时点走得快，空闲几乎停着，节奏本身就是状态
        val orbitSpeed = when (clip) {
            AvatarClip.THINK -> 2.2; AvatarClip.WORK -> 1.1
            AvatarClip.CONNECT -> 3.0; AvatarClip.CALL -> 0.6; AvatarClip.IDLE -> 0.25
        }
        val orbitR = r * 0.80f
        ring.strokeWidth = r * 0.018f
        c.drawCircle(cx, cy, orbitR, ring)
        val a = t * orbitSpeed - PI / 2
        val pulse = if (clip == AvatarClip.CONNECT) 1.0 + 0.35 * sin(t * 6.0) else 1.0
        c.drawCircle(cx + (orbitR * cos(a)).toFloat(), cy + (orbitR * sin(a)).toFloat(),
            (r * 0.075 * pulse).toFloat(), dot)

        // 胶囊（岛本体），空闲和通话有呼吸，干活时稳住
        val breathe = when (clip) {
            AvatarClip.IDLE -> sin(t * 2.0) * 0.018
            AvatarClip.CALL -> sin(t * 3.4) * 0.012
            else -> sin(t * 2.6) * 0.006
        }
        val pw = r * 1.12f * (1 + breathe).toFloat()
        val ph = r * 0.46f * (1 + breathe).toFloat()
        val py = cy - r * 0.06f + (sin(t * 2.0) * r * 0.015).toFloat()
        c.drawRoundRect(RectF(cx - pw / 2, py - ph / 2, cx + pw / 2, py + ph / 2),
            ph / 2, ph / 2, pill)

        // 三根声波条：干活快跳，通话像人声，思考依次起落，空闲近乎平
        bar.strokeWidth = r * 0.085f
        for (i in -1..1) {
            val amp = when (clip) {
                AvatarClip.WORK -> 0.35 + 0.65 * abs(sin(t * 7.0 + i * 1.9))
                AvatarClip.CALL -> 0.25 + 0.75 * abs(sin(t * 4.2 + i * 2.4) * sin(t * 1.3 + i))
                AvatarClip.THINK -> 0.30 + 0.55 * (0.5 + 0.5 * sin(t * 3.0 - i * 1.2))
                AvatarClip.CONNECT -> 0.30 + 0.40 * (0.5 + 0.5 * sin(t * 5.0 - i * 1.5))
                AvatarClip.IDLE -> 0.34 + 0.10 * sin(t * 2.0 + i * 0.8)
            }
            val bh = (ph * 0.58 * amp).toFloat().coerceAtLeast(r * 0.07f)
            val x = cx + i * r * 0.24f
            c.drawLine(x, py - bh / 2, x, py + bh / 2, bar)
        }

        // 岛下的水纹，两道短弧，慢慢错相位
        water.strokeWidth = r * 0.035f
        for (i in 0..1) {
            val ww = r * (0.52f - i * 0.16f) *
                (1 + 0.06 * sin(t * 2.0 + i * 1.7)).toFloat()
            val wy = cy + r * (0.40f + i * 0.15f)
            c.drawLine(cx - ww / 2, wy, cx + ww / 2, wy, water)
        }
    }

    fun bitmap(size: Int, clip: AvatarClip = AvatarClip.IDLE): Bitmap {
        val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        draw(Canvas(out), size.toFloat(), size.toFloat(), 0L, clip)
        return out
    }
}

/** 默认图形的活视图：只在真露着脸的时候逐帧重画，藏起来就停。 */
class DefaultArtworkView(ctx: Context) : View(ctx) {
    @Volatile var clip: AvatarClip = AvatarClip.IDLE
    @Volatile var active = true

    override fun onDraw(c: Canvas) {
        DefaultArtwork.draw(c, width.toFloat(), height.toFloat(),
            System.currentTimeMillis(), clip)
        if (active && visibility == VISIBLE) postInvalidateOnAnimation()
    }
}

/**
 * 一个图案槽，岛左右两槽、长按页、主页共用。它只问 AvatarSource
 * 「现在该显示什么」，自己不认识任何具体形象：
 * - 抓包到视频 → MediaPlayer 硬解循环（TextureView 圆裁，通话槽可开口型门）
 * - 抓包到图片 / 本地选图 → ImageView 等比裁满圆
 * - 其余一切情况 → DefaultArtwork 现画
 *
 * 来源或素材变了靠 [refreshSource] 对账：每次 setClip 都顺带比一次签名，
 * 签名没变就不动播放器，循环相位连续，状态小变化不重启。
 */
class IslandAvatarView(ctx: Context) : FrameLayout(ctx) {
    private val texture = TextureView(ctx)
    private val image = ImageView(ctx).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
    private val drawn = DefaultArtworkView(ctx)

    private var player: MediaPlayer? = null
    private var surface: Surface? = null
    private var clip: AvatarClip = AvatarClip.IDLE
    private var phaseMs = 0
    private var shownKey = ""
    private var active = true
    private var prepared = false
    private var voiceGated = false
    private val lipGate = LipSyncGate()
    private val lipHandler = Handler(Looper.getMainLooper())
    private var lipLogged = ""
    private val lipTick = object : Runnable {
        override fun run() {
            applyLipGate()
            if (voiceGated) lipHandler.postDelayed(this, 45)
        }
    }

    init {
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(v: View, o: Outline) { o.setOval(0, 0, v.width, v.height) }
        }
        clipToOutline = true
        // 默认图形垫底且永远在：视频首帧没到、图片还没解出来的时候，
        // 槽里也有一座岛，不闪黑块更不空白
        addView(drawn, LayoutParams(-1, -1))
        addView(image, LayoutParams(-1, -1))
        texture.isOpaque = true // transparent TextureView + YUV decode greens in small windows
        addView(texture, LayoutParams(-1, -1))
        image.visibility = GONE
        texture.visibility = GONE
        texture.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                if (w > 0 && h > 0) st.setDefaultBufferSize(w, h)
                surface = Surface(st)
                val key = shownKey
                shownKey = ""           // 表面刚到，把该播的真播起来
                if (key.isNotEmpty()) refreshSource()
            }
            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {
                player?.let { if (prepared) applyCrop(it.videoWidth, it.videoHeight) }
            }
            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                stopPlayer(); surface?.release(); surface = null; shownKey = ""
                return true
            }
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
        }
    }

    fun setClip(next: AvatarClip?, phase: Int = 0) {
        if (next != null && next != clip) { clip = next; phaseMs = phase; drawn.clip = next }
        refreshSource()
    }

    /** 对账：来源、槽位、素材文件和它的修改时间拼成签名，变了才换显示。 */
    fun refreshSource() {
        val kind = AvatarSource.kind(context)
        val file: File? = when (kind) {
            AvatarSourceKind.CAPTURE -> AvatarSource.capturedFile(context, clip)
            AvatarSourceKind.LOCAL -> AvatarSource.localFile(context)
            else -> null
        }
        val key = kind.key + "|" + clip.key + "|" +
            (file?.let { it.absolutePath + "@" + it.lastModified() } ?: "drawn")
        if (key == shownKey) return
        shownKey = key
        drawn.clip = clip
        when {
            file == null -> showDrawn()
            file.extension.lowercase() in setOf("mp4", "webm") -> showVideo(file)
            else -> showImage(file)
        }
    }

    private fun showDrawn() {
        stopPlayer()
        texture.visibility = GONE; image.visibility = GONE
        drawn.active = active; drawn.invalidate()
    }

    private fun showImage(file: File) {
        stopPlayer()
        texture.visibility = GONE
        val bmp = try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= 512) sample *= 2
            BitmapFactory.decodeFile(file.absolutePath,
                BitmapFactory.Options().apply { inSampleSize = sample })
        } catch (e: Exception) { null }
        if (bmp == null) {
            // 图坏了就画默认的，日志留一句，不让槽空着
            Log.w(TAG, "artwork image undecodable, drawn fallback")
            image.visibility = GONE; drawn.active = active; drawn.invalidate()
            return
        }
        image.setImageBitmap(bmp)
        image.visibility = VISIBLE
        drawn.active = false
    }

    private fun showVideo(file: File) {
        image.visibility = GONE
        texture.visibility = VISIBLE
        val surf = surface ?: return   // 表面没到就先露着默认图形，到了会再对账
        try {
            stopPlayer()
            val p = MediaPlayer()
            player = p
            p.setSurface(surf)
            p.setVolume(0f, 0f)       // 图案不许出声，更不许碰通话的音频路由
            p.isLooping = true
            p.setOnPreparedListener {
                prepared = true
                applyCrop(it.videoWidth, it.videoHeight)
                drawn.active = false
                try { if (phaseMs in 1 until it.duration) it.seekTo(phaseMs) }
                catch (ignored: Exception) {}
                if (voiceGated) applyLipGate() else if (active) it.start()
            }
            p.setOnErrorListener { _, what, extra ->
                Log.w(TAG, "artwork video error what=" + what + " extra=" + extra)
                prepared = false
                texture.visibility = GONE; drawn.active = active; drawn.invalidate()
                true
            }
            p.setDataSource(file.absolutePath)
            p.prepareAsync()
        } catch (e: Exception) {
            Log.w(TAG, "artwork video start", e)
            texture.visibility = GONE; drawn.active = active; drawn.invalidate()
        }
    }

    /** 等比填满方槽（center crop），竖素材纵向取上四分之一处，头不贴顶。 */
    private fun applyCrop(vw: Int, vh: Int) {
        if (vw <= 0 || vh <= 0 || width <= 0 || height <= 0) return
        val m = Matrix()
        val viewRatio = width.toFloat() / height
        val videoRatio = vw.toFloat() / vh
        if (videoRatio > viewRatio) {
            m.setScale(videoRatio / viewRatio, 1f, width / 2f, height / 2f)
        } else if (videoRatio < viewRatio) {
            val sy = viewRatio / videoRatio
            m.setScale(1f, sy)
            m.postTranslate(0f, -(sy - 1f) * height * 0.25f)
        }
        texture.setTransform(m)
    }

    /**
     * 口型门（只给岛右槽通话图案开）：下行真电平判说话，出声才动、停顿停住。
     * 通用版不知道素材哪一帧闭嘴，所以原地停，不猜闭嘴点。电平不新鲜
     * 或没在通话，门都判没在说 —— 绝不回退假循环冒充同步。
     */
    fun setVoiceGated(on: Boolean) {
        if (voiceGated == on) return
        voiceGated = on
        lipHandler.removeCallbacks(lipTick)
        lipGate.reset()
        if (on) lipHandler.post(lipTick)
    }

    private fun applyLipGate() {
        val p = player ?: return
        if (!prepared || !active) return
        val now = System.currentTimeMillis()
        val speaking = lipGate.update(now, AudioLevels.remoteRms,
            AudioLevels.fresh(now), IslandState.inCallNow && !IslandPhase.holdOn)
        try {
            if (speaking && !p.isPlaying) { p.start(); lipLog("下行出声，通话图案开始动") }
            else if (!speaking && p.isPlaying) { p.pause(); lipLog("下行停了，通话图案停住") }
        } catch (e: Exception) { Log.w(TAG, "lip gate", e) }
    }

    private fun lipLog(msg: String) {
        if (msg == lipLogged) return
        lipLogged = msg
        RunLog.i("通话", msg)
    }

    /** 熄屏/隐藏暂停，回来续播。 */
    fun setActive(on: Boolean) {
        if (active == on) { drawn.active = on && texture.visibility != VISIBLE && image.visibility != VISIBLE; return }
        active = on
        drawn.active = on && texture.visibility != VISIBLE && image.visibility != VISIBLE
        if (on) drawn.invalidate()
        val p = player ?: return
        try {
            if (!on) { if (p.isPlaying) p.pause() }
            else if (prepared && !p.isPlaying && !voiceGated) p.start()
        } catch (e: Exception) { Log.w(TAG, "active " + on, e) }
    }

    private fun stopPlayer() {
        try { player?.release() } catch (ignored: Exception) {}
        player = null; prepared = false
    }

    fun release() {
        lipHandler.removeCallbacks(lipTick)
        stopPlayer()
        surface?.release(); surface = null
    }

    companion object { private const val TAG = "MuseIslandAvatar" }
}
