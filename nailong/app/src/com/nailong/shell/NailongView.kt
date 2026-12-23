package com.nailong.shell

import android.content.Context
import android.graphics.Canvas
import android.view.View

/** 活的奶龙：高清原图平滑变换逐帧渲染（呼吸/摇摆/点头跟真实状态）。 */
class NailongView(ctx: Context) : View(ctx) {
    init {
        setLayerType(LAYER_TYPE_HARDWARE, null)
    }

    override fun onDraw(c: Canvas) {
        super.onDraw(c)
        NailongRenderer.drawFullBody(
            c, context, width.toFloat(), height.toFloat(),
            System.currentTimeMillis(),
            NailongRenderer.modeOf(FocusNotif.curState)
        )
        postInvalidateOnAnimation()
    }
}
