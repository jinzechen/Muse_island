package io.github.jinzechen.museisland

import android.content.Context

/** s118:激活自动通话开关。默认关——长按/点岛中间进长按页文字态,
 *  手动点通话才拨号,发送不被拨号闸挡;开才激活即自动拨号。
 *  SharedPreferences持久化,重启保留。 */
object AppPrefs {
    private const val PREFS = "app_prefs"
    private const val KEY_AUTO_CALL = "auto_call_on_activate"
    fun autoCall(ctx: Context): Boolean = try {
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_AUTO_CALL, false)
    } catch (e: Exception) { false }
    fun setAutoCall(ctx: Context, on: Boolean) {
        try {
            ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_AUTO_CALL, on).apply()
            RunLog.i("设置", "激活自动通话=" + on + "(已持久化,重启保留)")
        } catch (e: Exception) {}
    }
}
