package io.github.jinzechen.museisland

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import org.json.JSONObject
import java.io.File

/**
 * 灵动岛图案从哪来 —— 开源版的必选项，仓库自己不带任何角色形象。
 *
 * 三选一（设置里选，见 AvatarSourcePicker）：
 * - [CAPTURE] 图案抓包：使用者自己在 App 内登录官方 Muse 页面后，页面把
 *   它自己正在用的形象素材交回来，存这台手机的应用私有目录。边界在
 *   AvatarCapture 里写死了：不读 cookies、不导出会话、素材不出手机。
 * - [LOCAL] 本地选图：系统文件选择器选一张图，复制进私有目录，所有状态共用。
 * - [DEFAULT] 内置默认：DefaultArtwork 用 Canvas 现画的中性图形（岛形胶囊
 *   加声波条加轨道点），不引用任何现成角色或商标素材。
 *
 * 没选过是 [UNSET]，不是第四种图案：岛先画内置默认并挂一行提示，
 * 点图案或去设置就能选。任何一种来源的素材缺了、坏了，也都退回默认图形，
 * 不空白、不崩。存储契约见 android/INTERFACE.md。
 */
enum class AvatarSourceKind(val key: String, val title: String) {
    UNSET("", "还没选"),
    CAPTURE("capture", "图案抓包"),
    LOCAL("local", "本地选图"),
    DEFAULT("default", "内置默认");

    companion object {
        fun of(key: String?): AvatarSourceKind =
            values().firstOrNull { it.key.isNotEmpty() && it.key == key } ?: UNSET
    }
}

/** 状态类别。抓包素材按这个分类落盘；本地图和默认图形所有状态共用一套画法。 */
enum class AvatarClip(val key: String) {
    IDLE("idle"), WORK("work"), THINK("think"), CONNECT("connect"), CALL("call");

    companion object {
        fun ofKey(key: String?): AvatarClip? = values().firstOrNull { it.key == key }

        /** 抓包盘点用的类别词 → 槽位。听/说没有单独素材时并进最接近的槽。 */
        fun ofCaptureCategory(cat: String): AvatarClip = when (cat) {
            "idle", "listen" -> IDLE
            "think" -> THINK
            "call", "speak" -> CALL
            "connect" -> CONNECT
            else -> WORK
        }
    }
}

object AvatarSource {
    fun kind(ctx: Context): AvatarSourceKind =
        AvatarSourceKind.of(AppConfig.prefs(ctx).getString(AppConfig.KEY_AVATAR_SOURCE, null))

    fun choose(ctx: Context, kind: AvatarSourceKind) {
        AppConfig.prefs(ctx).edit()
            .putString(AppConfig.KEY_AVATAR_SOURCE, kind.key).apply()
        RunLog.i("图案", "图案来源选了「" + kind.title + "」")
        IslandState.officialListener?.run()   // 岛当场换，不等下一次状态推送
    }

    /** 岛上要不要挂引导行，挂什么。素材齐了就闭嘴。 */
    fun hint(ctx: Context): String? = when (kind(ctx)) {
        AvatarSourceKind.UNSET -> "还没选图案 · 点这里选"
        AvatarSourceKind.CAPTURE ->
            if (capturedClips(ctx).isEmpty()) "等抓包 · 打开网页登录" else null
        AvatarSourceKind.LOCAL ->
            if (localFile(ctx) == null) "还没选图 · 点这里选" else null
        AvatarSourceKind.DEFAULT -> null
    }

    // ---- 本地选图 -------------------------------------------------------

    private fun localDir(ctx: Context): File =
        File(ctx.applicationContext.filesDir, "avatar-local").apply { mkdirs() }

    fun localFile(ctx: Context): File? {
        val name = AppConfig.prefs(ctx).getString(AppConfig.KEY_AVATAR_LOCAL_FILE, null)
            ?: return null
        val f = File(localDir(ctx), name)
        return if (f.exists() && f.length() > 0) f else null
    }

    /**
     * 把使用者在系统选择器里选的图复制进私有目录。只读这一张被授权的 Uri，
     * 不申请相册权限；解不出尺寸的（坏文件、其实不是图）当场拒掉，旧图留着。
     * 返回 null = 成功，字符串 = 给使用者看的失败原因。
     */
    fun importLocal(ctx: Context, uri: Uri): String? {
        return try {
            val bytes = ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                ?: return "这张图读不出来，换一张试试"
            if (bytes.size > 16 * 1024 * 1024) return "图太大了（超过 16MB），选一张小一点的"
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return "这不是能显示的图片"
            val ext = when (bounds.outMimeType) {
                "image/png" -> "png"; "image/webp" -> "webp"; "image/gif" -> "gif"
                else -> "jpg"
            }
            val dir = localDir(ctx)
            val f = File(dir, "artwork." + ext)
            val tmp = File(dir, "artwork.tmp")
            tmp.writeBytes(bytes)
            dir.listFiles()?.forEach { if (it != tmp) it.delete() }
            if (!tmp.renameTo(f)) { tmp.copyTo(f, overwrite = true); tmp.delete() }
            AppConfig.prefs(ctx).edit()
                .putString(AppConfig.KEY_AVATAR_LOCAL_FILE, f.name).apply()
            choose(ctx, AvatarSourceKind.LOCAL)
            RunLog.i("图案", "本地图案导入了 " + bounds.outWidth + "x" + bounds.outHeight +
                " " + ext + "，只存应用私有目录")
            null
        } catch (e: Exception) {
            RunLog.w("图案", "本地图案导入失败：" + e.javaClass.simpleName)
            "导入没成功，换一张图试试"
        }
    }

    // ---- 抓包素材 -------------------------------------------------------

    fun capturedDir(ctx: Context): File =
        File(ctx.applicationContext.filesDir, "avatar-captured").apply { mkdirs() }

    private fun indexFile(ctx: Context): File = File(capturedDir(ctx), "index.json")

    @Synchronized
    private fun readIndex(ctx: Context): JSONObject = try {
        val f = indexFile(ctx)
        if (f.exists()) JSONObject(f.readText()) else JSONObject()
    } catch (e: Exception) { JSONObject() }

    /** 每个槽位当前认领的素材文件；索引指向的文件没了就不算有。 */
    fun capturedClips(ctx: Context): Map<AvatarClip, File> {
        val index = readIndex(ctx)
        val out = HashMap<AvatarClip, File>()
        for (clip in AvatarClip.values()) {
            val name = index.optJSONObject(clip.key)?.optString("file") ?: continue
            val f = File(capturedDir(ctx), name)
            if (name.isNotEmpty() && f.exists() && f.length() > 0) out[clip] = f
        }
        return out
    }

    fun capturedFile(ctx: Context, clip: AvatarClip): File? {
        val clips = capturedClips(ctx)
        // 某个状态还没抓到就先借最接近的：宁可动作不对，也别在自家形象和
        // 默认图形之间跳来跳去。全部没有才返回 null，视图退回默认图形。
        return clips[clip] ?: when (clip) {
            AvatarClip.CONNECT -> clips[AvatarClip.IDLE] ?: clips[AvatarClip.WORK]
            AvatarClip.THINK -> clips[AvatarClip.WORK] ?: clips[AvatarClip.IDLE]
            AvatarClip.CALL -> clips[AvatarClip.WORK] ?: clips[AvatarClip.IDLE]
            AvatarClip.WORK -> clips[AvatarClip.IDLE]
            AvatarClip.IDLE -> clips[AvatarClip.WORK]
        } ?: clips.values.firstOrNull()
    }

    fun capturedSha(ctx: Context, clip: AvatarClip): String =
        readIndex(ctx).optJSONObject(clip.key)?.optString("sha256") ?: ""

    /**
     * 抓包交回一件素材时认领槽位。页面上不止形象一件图，所以认领要比一比：
     * 视频赢图片，同类比页面给的位置分（越像胶囊形象分越低），
     * 输了的只留在盘点缓存里不上岛。返回 true = 这件上岛了。
     */
    @Synchronized
    fun registerCaptured(ctx: Context, clip: AvatarClip, bytes: ByteArray, ext: String,
                         sha256: String, format: String, score: Double): Boolean {
        val isVideo = ext == "mp4" || ext == "webm"
        if (!isVideo && ext !in setOf("png", "jpg", "webp", "gif")) return false
        val index = readIndex(ctx)
        val cur = index.optJSONObject(clip.key)
        if (cur != null && cur.optString("sha256") == sha256) return false
        if (cur != null) {
            val curVideo = cur.optBoolean("video")
            if (curVideo && !isVideo) return false
            if (curVideo == isVideo && cur.optDouble("score", 0.0) <= score &&
                File(capturedDir(ctx), cur.optString("file")).exists()) return false
        }
        val dir = capturedDir(ctx)
        val f = File(dir, clip.key + "." + ext)
        val tmp = File(dir, clip.key + ".tmp")
        tmp.writeBytes(bytes)
        dir.listFiles()?.forEach {
            if (it != tmp && it.name.startsWith(clip.key + ".")) it.delete()
        }
        if (!tmp.renameTo(f)) { tmp.copyTo(f, overwrite = true); tmp.delete() }
        index.put(clip.key, JSONObject()
            .put("file", f.name).put("sha256", sha256).put("format", format)
            .put("video", isVideo).put("score", score)
            .put("atMs", System.currentTimeMillis()))
        indexFile(ctx).writeText(index.toString(2))
        RunLog.i("图案", "抓包素材上岛 " + clip.key + " " + format + " " +
            bytes.size / 1024 + "KB（只存这台手机）")
        IslandState.officialListener?.run()
        return true
    }

    /** 使用者要求重抓时清掉认领和盘点缓存，下次页面健康就从头抓。 */
    @Synchronized
    fun clearCaptured(ctx: Context) {
        capturedDir(ctx).deleteRecursively()
        File(ctx.applicationContext.filesDir, "avatar-cache").deleteRecursively()
        AvatarCapture.resetSeen()
        RunLog.i("图案", "抓包素材清了，下次打开网页会重抓")
        IslandState.officialListener?.run()
    }
}

object AvatarAssets {
    /**
     * 状态词 → 槽位。状态文字本身原样上岛、不改写，这里只决定播哪一槽。
     * 未知忙碌词默认 WORK；空状态返回 null，岛停在最后的样子不跳。
     */
    private val RULES: List<Pair<Array<String>, AvatarClip>> = listOf(
        arrayOf("连接", "接通", "重连", "上线", "欢迎", "打招呼",
            "connecting", "reconnecting") to AvatarClip.CONNECT,
        arrayOf("思考", "分析中", "想一想", "thinking") to AvatarClip.THINK,
        arrayOf("空闲", "暂停", "待命", "就绪", "听", "说话", "外放",
            "idle", "listening", "paused") to AvatarClip.IDLE,
    )

    fun clipOf(status: String?): AvatarClip? {
        val s = status?.trim() ?: return null
        if (s.isEmpty()) return null
        if (s == "Muse") return AvatarClip.IDLE
        val low = s.lowercase()
        for ((words, clip) in RULES) for (w in words) if (low.contains(w)) return clip
        return AvatarClip.WORK
    }

    /**
     * 页面当前在播哪条视频（页面对视频字节算 SHA-256 报上来）就对到哪个槽。
     * 只有抓包来源有哈希可对；对不上返回 null，调用方退回按状态词选。
     */
    fun clipBySha(ctx: Context, sha: String?): AvatarClip? {
        if (sha.isNullOrEmpty()) return null
        if (AvatarSource.kind(ctx) != AvatarSourceKind.CAPTURE) return null
        return AvatarClip.values().firstOrNull { AvatarSource.capturedSha(ctx, it) == sha }
    }
}
