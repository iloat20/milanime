package com.milanime

import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader

/**
 * v0.9.277：交互式玻璃高光（对标 iOS 26 Liquid Glass interactive / UIGlassEffect.isInteractive）。
 *
 * 手指按下 / 移动时，在玻璃表面叠一层跟随触点的柔和白色镜面光斑（中心亮、边缘渐隐），
 * 玻璃从「静态受光」变成「跟着手指反光」。实现刻意保持轻量：
 * - 纯 Canvas 叠加，不重建 RenderEffect / RuntimeShader，不触发 Backdrop 重算；
 * - RadialGradient 只在首次使用时创建一次，跟随触点只更新 Matrix 平移与画笔 alpha（零 shader 重建）；
 * - 只在按下期间存在，抬手即消失，静态 / 空闲帧零开销。
 */
internal object GlassTouchGlowPolicy {
    /** 光斑半径（dp）：约为一个键帽宽度，覆盖触点周围小片玻璃 */
    const val RADIUS_DP = 64f

    /** 深色玻璃：白 18% 左右，光斑明显但不抢文字 */
    const val DARK_ALPHA = 46

    /** 浅色玻璃：白 13% 左右，柔和不过曝 */
    const val LIGHT_ALPHA = 34

    fun alpha(darkTheme: Boolean): Int = if (darkTheme) DARK_ALPHA else LIGHT_ALPHA

    fun radiusPx(density: Float): Float = RADIUS_DP * density
}

internal class GlassTouchGlow {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val matrix = Matrix()
    private var shader: RadialGradient? = null

    /** 在 (cx, cy) 画一团半径 radiusPx 的白色柔光；由调用方负责裁剪到玻璃元素形状内。 */
    fun draw(canvas: Canvas, cx: Float, cy: Float, radiusPx: Float, alpha: Int) {
        if (radiusPx <= 0f || alpha <= 0) return
        val s = shader ?: RadialGradient(
            0f, 0f, 1f,
            intArrayOf(0xFFFFFFFF.toInt(), 0x99FFFFFF.toInt(), 0x00FFFFFF),
            floatArrayOf(0f, 0.45f, 1f),
            Shader.TileMode.CLAMP,
        ).also { shader = it }
        matrix.setScale(radiusPx, radiusPx)
        matrix.postTranslate(cx, cy)
        s.setLocalMatrix(matrix)
        paint.shader = s
        paint.alpha = alpha.coerceIn(0, 255)
        canvas.drawCircle(cx, cy, radiusPx, paint)
    }
}
