package com.nailong.shell

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.View

/**
 * 网页态的底（v23 黑屏轮）。旧版是整屏不透明 View：会话窗
 * VOICE_INTERACTION 在这台 HyperOS 上 mBaseLayer=211000，网页窗
 * APPLICATION_OVERLAY 只有 111000，整屏底正好把网页和提示层全盖住
 * ——v22 三次像素判黑均值 16.5 就是这块底的亮度，Chromium 画没画
 * 在底下根本看不见。
 *
 * 现在只画网页区之外的上下两带（上带托岛、下带托坞和能量条），
 * 中间整块透明，网页从会话窗的透明区露出来。默认几何也必须中间
 * 透明：宁可露桌面一缝，不许再整屏盖网页。禁止给它 setBackgroundColor。
 */
object BackdropBandPolicy {
    /** 两带矩形（y 区间，左闭右开）。中间 [webTop, webBottom) 永不覆盖。 */
    fun bands(height: Int, webTop: Int, webBottom: Int): List<IntRange> {
        if (height <= 0) return emptyList()
        val top = webTop.coerceIn(0, height)
        val bottom = webBottom.coerceIn(top, height)
        val out = ArrayList<IntRange>(2)
        if (top > 0) out.add(0 until top)
        if (bottom < height) out.add(bottom until height)
        return out
    }
}

class WebBackdropView(ctx: Context) : View(ctx) {
    private val paint = Paint().apply { color = 0xFF101014.toInt() }
    private var webTopPx = 0
    private var webBottomPx = Int.MAX_VALUE   // 没喂几何时下带为空，中间透明

    fun setWebBand(topPx: Int, bottomPx: Int) {
        if (topPx == webTopPx && bottomPx == webBottomPx) return
        webTopPx = topPx; webBottomPx = bottomPx
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        for (band in BackdropBandPolicy.bands(height, webTopPx, webBottomPx)) {
            canvas.drawRect(0f, band.first.toFloat(), width.toFloat(),
                (band.last + 1).toFloat(), paint)
        }
    }
}
