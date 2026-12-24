package com.nailong.shell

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

    // s252 亲手改助理让行：到期时刻持久化，守护重启也不许立刻抢回。
    private const val KEY_ASSISTANT_YIELD_UNTIL = "assistant_manual_yield_until"
    fun assistantYieldUntil(ctx: Context): Long = try {
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getLong(KEY_ASSISTANT_YIELD_UNTIL, 0L)
    } catch (e: Exception) { 0L }
    fun setAssistantYieldUntil(ctx: Context, until: Long) {
        try {
            ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putLong(KEY_ASSISTANT_YIELD_UNTIL, until).apply()
        } catch (e: Exception) {}
    }

    // s276 用户暂停被动监听持久化：以前只在进程内静态字段，进程一死
    // 就丢，补启动把守护录音拉回来（2026-12-24 23:39 实锤）。
    private const val KEY_USER_PAUSED = "user_paused_guard"
    fun userPaused(ctx: Context): Boolean = try {
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_USER_PAUSED, true) // s279默认暂停与guard默认关双一致
    } catch (e: Exception) { false }
    fun setUserPaused(ctx: Context, paused: Boolean) {
        try {
            ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_USER_PAUSED, paused).apply()
        } catch (e: Exception) {}
    }
}
