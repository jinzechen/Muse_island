package io.github.jinzechen.museisland

import android.content.Context
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.PowerManager
import android.view.View
import android.animation.ValueAnimator
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import kotlin.math.max

/**
 * 液态玻璃控件底（s250 三部曲定案）：学 QWEA0/Liquid-Glass-Android
 * （MIT，保留声明见工程报告）的透镜公式——圆角盒 SDF 求法线、斜面
 * 剖面 slope=edge²、沿法线向内采样、RGB 分开采样出色散、双瓣受光
 * 高光；采样源不用它那套每帧重绘父级，改采已算好的静态毛玻璃
 * 图（FrostedBackdrop.blurred），通话时不加全屏活。
 *
 * 只给功能层：输入胶囊、圆钮、横幅（HIG materials.md › Liquid Glass
 * 内容层不用玻璃、克制使用）。岛冻结不动，不进这里。
 * 退路：API<33 / AGSL 编译失败 / 省电模式 / 没模糊图 → 原 GLASS_FILL
 * 平涂+顶部高光+细描边，观感不倒退。
 */
class LiquidGlassDrawable(
    private val ctx: Context,
    private val radiusPx: Float,
    private val fill: Int = IslandColors.GLASS_FILL,
    private val stroke: Int = IslandColors.BORDER_SOFT
) : Drawable() {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; color = stroke
    }
    private val rect = RectF()
    private val loc = IntArray(2)
    private var shader: android.graphics.RuntimeShader? = null
    private var shaderTried = false
    private var sampledBitmap: android.graphics.Bitmap? = null
    // s253 Liquid Press：按压进度 0..1（QWEA0 公式收一档 + Abdullajon rim 增亮）
    private var press = 0f
    private var pressAnim: ValueAnimator? = null
    override fun isStateful(): Boolean = true
    override fun onStateChange(state: IntArray): Boolean {
        val down = state.contains(android.R.attr.state_pressed)
        val target = if (down) 1f else 0f
        if (target == press && pressAnim == null) return false
        pressAnim?.cancel()
        pressAnim = ValueAnimator.ofFloat(press, target).apply {
            duration = if (down) 140 else 320
            interpolator = if (down) DecelerateInterpolator() else OvershootInterpolator(1.4f)
            addUpdateListener { press = (it.animatedValue as Float).coerceIn(-0.15f, 1f); invalidateSelf() }
            start()
        }
        return true
    }

    private fun powerSave(): Boolean = try {
        (ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager)
            ?.isPowerSaveMode == true
    } catch (e: Exception) { false }

    private fun lensShader(): android.graphics.RuntimeShader? {
        if (shaderTried) return shader
        shaderTried = true
        if (Build.VERSION.SDK_INT < 33) return null
        shader = try {
            android.graphics.RuntimeShader(AGSL)
        } catch (e: Exception) {
            RunLog.w("玻璃", "液态玻璃 AGSL 编译失败，退平涂：" + e.message); null
        }
        if (shader != null) RunLog.i("玻璃", "液态玻璃 AGSL 编译成功，控件层折射开")
        return shader
    }

    override fun draw(c: Canvas) {
        val b = bounds
        val w = b.width().toFloat(); val h = b.height().toFloat()
        if (w <= 0 || h <= 0) return
        val radius = minOf(radiusPx, h / 2f)
        rect.set(b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat())

        val bmp = FrostedBackdrop.blurred
        val sh = if (powerSave()) null else lensShader()
        var drewLens = false
        if (sh != null && bmp != null && !bmp.isRecycled && FrostedBackdrop.screenW > 0) {
            try {
                if (bmp !== sampledBitmap) {
                    sampledBitmap = bmp
                    sh.setInputShader("content",
                        BitmapShader(bmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP))
                }
                // 控件在屏幕上的位置 → 模糊图坐标（图是整屏 1/8 降采样）
                val host = callback as? View
                if (host != null) host.getLocationOnScreen(loc) else { loc[0] = 0; loc[1] = 0 }
                val kx = bmp.width.toFloat() / FrostedBackdrop.screenW
                val ky = bmp.height.toFloat() / FrostedBackdrop.screenH
                val d = ctx.resources.displayMetrics.density
                sh.setFloatUniform("viewSize", w, h)
                sh.setFloatUniform("radius", radius)
                sh.setFloatUniform("origin", (loc[0] + b.left) * kx, (loc[1] + b.top) * ky)
                sh.setFloatUniform("scale", kx, ky)
                sh.setFloatUniform("bevel", 14f * d)
                sh.setFloatUniform("refractPx", 9f * d)
                sh.setFloatUniform("dispersion", 0.35f)
                sh.setFloatUniform("press", press)
                sh.setFloatUniform("touchPos", w / 2f, h / 2f)
                sh.setFloatUniform("fillColor",
                    android.graphics.Color.red(fill) / 255f,
                    android.graphics.Color.green(fill) / 255f,
                    android.graphics.Color.blue(fill) / 255f,
                    android.graphics.Color.alpha(fill) / 255f)
                paint.shader = sh; paint.alpha = 255
                c.drawRect(rect, paint)
                paint.shader = null
                drewLens = true
            } catch (e: Exception) {
                RunLog.w("玻璃", "液态玻璃绘制失败，本会话退平涂：" + e.message)
                shader = null; paint.shader = null
            }
        }
        if (!drewLens) {
            // 平涂退路：原 GLASS_FILL + 顶部受光渐变（与旧观感一致）
            paint.color = fill; paint.alpha = 255
            c.drawRoundRect(rect, radius, radius, paint)
            paint.shader = LinearGradient(0f, rect.top, 0f, rect.top + h * 0.55f,
                0x24FFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP)
            c.drawRoundRect(rect, radius, radius, paint)
            paint.shader = null
        }
        border.strokeWidth = max(1f, ctx.resources.displayMetrics.density * 0.7f)
        val inset = border.strokeWidth / 2f
        c.drawRoundRect(RectF(rect.left + inset, rect.top + inset,
            rect.right - inset, rect.bottom - inset), radius, radius, border)
    }

    override fun setAlpha(alpha: Int) { paint.alpha = alpha }
    override fun setColorFilter(cf: ColorFilter?) { paint.colorFilter = cf }
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    companion object {
        // 透镜公式学 QWEA0 GlassLensRenderer.LENS_AGSL（MIT）后按本应用
        // 静态采样改写：content 是整屏模糊图，origin/scale 把控件坐标
        // 映回图坐标；折射向内采（iOS 式），色散三通道分开。
        private const val AGSL = """
            uniform shader content;
            uniform float2 viewSize;
            uniform float radius;
            uniform float2 origin;
            uniform float2 scale;
            uniform float bevel;
            uniform float refractPx;
            uniform float dispersion;
            uniform float press;
            uniform float2 touchPos;
            uniform float4 fillColor;

            float sdRoundBox(float2 p, float2 b, float r) {
                float2 q = abs(p) - b + r;
                return length(max(q, float2(0.0))) + min(max(q.x, q.y), 0.0) - r;
            }
            float sdf(float2 p) {
                return sdRoundBox(p - viewSize * 0.5, viewSize * 0.5, radius);
            }
            half4 main(float2 coord) {
                float d = sdf(coord);
                float cov = clamp(0.5 - d / 1.5, 0.0, 1.0);
                if (cov <= 0.004) { return half4(0.0); }
                float2 n = float2(
                    sdf(coord + float2(1.0, 0.0)) - sdf(coord - float2(1.0, 0.0)),
                    sdf(coord + float2(0.0, 1.0)) - sdf(coord - float2(0.0, 1.0)));
                float nl = length(n);
                n = (nl > 0.0001) ? n / nl : float2(0.0, -1.0);
                float t = clamp(-d / max(bevel, 1.0), 0.0, 1.0);
                float edge = 1.0 - t;
                float slope = edge * edge;
                float refr = refractPx * (1.0 + 0.4 * press);
                float2 offset = n * (-slope * refr);
                // 触点高斯鼓包（QWEA0 touchAmp，sigma 随控件）：指下背景聚拢=凸起
                float2 tp = coord - touchPos;
                float tr = length(tp);
                float sigma = max(max(viewSize.x, viewSize.y) * 0.5, 1.0);
                float bump = press * exp(-(tr * tr) / (sigma * sigma * 0.30));
                if (tr > 1.0) offset -= (tp / tr) * (bump * refr * 0.5);
                float2 base = origin + coord * scale;
                float2 o = offset * scale;
                float3 col = float3(
                    content.eval(base + o * (1.0 - dispersion * slope)).r,
                    content.eval(base + o).g,
                    content.eval(base + o * (1.0 + dispersion * slope)).b);
                // 提饱和 1.3（vibrancy 简版），再压进深色玻璃本体保白字可读
                float lum = dot(col, float3(0.2126, 0.7152, 0.0722));
                col = clamp(mix(float3(lum), col, 1.3), float3(0.0), float3(1.0));
                // 自适应 tint 轻量版（QWEA0 adaptiveTint 强度减半）：背景越亮
                // 玻璃本体压得越实，保白字可读；不翻亮、不改色相
                float adapt = smoothstep(0.35, 0.75, lum);
                col = mix(col, fillColor.rgb, clamp(fillColor.a * 0.82 + adapt * 0.07, 0.0, 0.95));
                // 双瓣受光：迎光左上、背光右下，侧向归零不留常亮描边
                float2 lightDir = normalize(float2(0.55, 0.83));
                float facing = dot(n, -lightDir);
                float lobe = pow(max(facing, 0.0), 4.5) + pow(max(-facing, 0.0), 4.5);
                float hair = clamp(1.0 - abs(d + 1.0) / 2.0, 0.0, 1.0);
                float glow = clamp(1.0 - (-d) / (bevel * 0.55), 0.0, 1.0)
                    * pow(max(facing, 0.0), 4.5);
                col += float3((hair * 0.55 * (1.0 + 0.6 * press) + glow * 0.10) * lobe * cov);
                col = clamp(col, float3(0.0), float3(1.0));
                return half4(half3(col * cov), half(cov));
            }
        """
    }
}

/** 功能层玻璃底的唯一造法：半径按控件形，填充/描边沿用设计令牌。 */
fun liquidGlassBg(ctx: Context, radiusPx: Float,
                  fill: Int = IslandColors.GLASS_FILL,
                  stroke: Int = IslandColors.BORDER_SOFT): Drawable =
    LiquidGlassDrawable(ctx, radiusPx, fill, stroke)
