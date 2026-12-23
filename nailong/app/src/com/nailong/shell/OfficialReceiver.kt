package com.nailong.shell

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.util.Log

/** LSPosed hook（Muse 进程内读官网胶囊 DOM）回传入口：只收状态文字+头像位置。 */
class OfficialReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, i: Intent?) {
        if (i == null) return
        val text = i.getStringExtra("text")
        var avatar: Rect? = null
        if (i.hasExtra("al")) {
            val rect = Rect(
                i.getIntExtra("al", 0), i.getIntExtra("at", 0),
                i.getIntExtra("ar", 0), i.getIntExtra("ab", 0)
            )
            if (rect.width() >= 40 && rect.height() >= 40) avatar = rect
        }
        Log.i("NailongOfficial", "hook data len=" + (text?.length ?: 0) + " avatar=" + avatar)
        OfficialSync.onHookData(ctx, text, avatar)
    }
}
