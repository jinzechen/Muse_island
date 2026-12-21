package io.github.jinzechen.museisland

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONObject

/**
 * 全部可配项的唯一入口。仓库里没有任何真实服务器、token 或个人账号：
 * 构建者把 android/config.example.json 复制成 android/config.json 再填，
 * build.sh 才会把它打进 assets；config.json 在 .gitignore 里。
 * 没填也照常能用 —— 上传和自定义 TTS 只是不启用，不会去连任何默认服务器。
 *
 * 运行时开关（图案来源、录音、助手显示名）存 SharedPreferences，
 * 它们是这台手机上使用者的选择，不属于构建配置。契约见 android/INTERFACE.md。
 */
object AppConfig {
    const val PREFS = "museisland"
    const val DEFAULT_WEB_HOME = "https://muse.ai/"
    const val DEFAULT_ASSISTANT_NAME = "Muse"

    const val KEY_AVATAR_SOURCE = "avatar_source"
    const val KEY_AVATAR_LOCAL_FILE = "avatar_local_file"
    const val KEY_RECORDING_ENABLED = "recording_enabled"
    const val KEY_ASSISTANT_NAME = "assistant_name"

    fun prefs(ctx: Context): SharedPreferences =
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @Volatile private var fileCache: JSONObject? = null

    /** assets/config.json；缺失或写坏都当空配置，绝不因此崩或回退到某个写死地址。 */
    private fun file(ctx: Context): JSONObject {
        fileCache?.let { return it }
        val parsed = try {
            ctx.applicationContext.assets.open("config.json").use {
                JSONObject(it.readBytes().toString(Charsets.UTF_8))
            }
        } catch (e: Exception) { JSONObject() }
        fileCache = parsed
        return parsed
    }

    private fun str(ctx: Context, key: String): String =
        file(ctx).optString(key, "").trim()

    /** 官方 Muse 页面地址。默认官网；自托管或测试环境可以在 config.json 改。 */
    fun webHomeUrl(ctx: Context): String =
        str(ctx, "web_home_url").ifEmpty { DEFAULT_WEB_HOME }

    /** 录音分段上传地址（使用者自己的服务器）。空 = 不上传，分段用完就删。 */
    fun uploadUrl(ctx: Context): String = str(ctx, "upload_url")

    /** 上传鉴权 token，和 upload_url 配套；只从本地 config.json 来，日志里不出现。 */
    fun uploadToken(ctx: Context): String = str(ctx, "upload_token")

    /** 可选的第三方 TTS 引擎包名。空 = 系统默认 TTS。 */
    fun ttsEnginePackage(ctx: Context): String = str(ctx, "tts_engine_package")

    /**
     * 使用者在 Muse 里给助手起的显示名。页面扫描靠它定位状态文字旁边的
     * 名字节点；没改过名就是 Muse。设置里能改，config.json 里能给初值。
     */
    fun assistantName(ctx: Context): String =
        prefs(ctx).getString(KEY_ASSISTANT_NAME, null)?.trim()?.ifEmpty { null }
            ?: str(ctx, "assistant_name").ifEmpty { DEFAULT_ASSISTANT_NAME }

    fun setAssistantName(ctx: Context, name: String) {
        prefs(ctx).edit().putString(KEY_ASSISTANT_NAME, name.trim()).apply()
    }

    /**
     * 持续录音默认关。守护服务起来、开机自启、看门狗拉起都不许顺手开录音；
     * 只有使用者在 App 里亲手打开，Recorder 才会跑。
     */
    fun recordingEnabled(ctx: Context): Boolean =
        prefs(ctx).getBoolean(KEY_RECORDING_ENABLED, false)

    fun setRecordingEnabled(ctx: Context, on: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_RECORDING_ENABLED, on).apply()
    }
}
