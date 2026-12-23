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

    // 亲手改助理让行：到期时刻持久化，守护重启也不许立刻抢回。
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

    // 助理对账启用闸（公开版默认关）：使用者亲手把本应用选成默认
    // 助理、守护亲眼见过三键指自己，才记启用；没启用过就永不进
    // 对账，不强抢、不刷日志。启用后被系统冲走才梯度写回，
    // 亲手改走让行（见 AssistantReclaim）。
    private const val KEY_ASSISTANT_GUARD = "assistant_guard_enabled"
    fun assistantGuardEnabled(ctx: Context): Boolean = try {
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_ASSISTANT_GUARD, false)
    } catch (e: Exception) { false }
    fun setAssistantGuardEnabled(ctx: Context, on: Boolean) {
        try {
            ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_ASSISTANT_GUARD, on).apply()
        } catch (e: Exception) {}
    }
}
