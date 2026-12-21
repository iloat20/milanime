package com.milanime

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable

/**
 * 快速连打期间复用的静态模糊底图。
 *
 * 只生成一张 32×24 的低位图（柔和纵向渐变 + 几团径向磨砂色斑），绘制时双线性放大铺满键盘矩形；
 * 同一尺寸/主题下永久复用，不随按键帧重新生成，也不触发实时背景模糊。
 * 浅色主题给接近白纸的冷白磨砂；深色主题给中性炭黑磨砂。
 */
internal class StaticFrostedBackdropDrawable : Drawable() {
    private var frozen = false
    private var darkTheme = false
    private var cornerTop = 0f
    private var cornerBottom = 0f
    private var bitmap: Bitmap? = null
    private var bitmapDark = false
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val clipPath = Path()
    private val clipRect = RectF()
    private val radii = FloatArray(8)

    /**
     * 切换实时模糊/静态底图与主题、圆角。返回 true 表示外观有变化，调用方需要刷新窗口。
     */
    fun update(frozen: Boolean, darkTheme: Boolean, cornerTopPx: Float, cornerBottomPx: Float): Boolean {
        val ct = cornerTopPx.coerceAtLeast(0f)
        val cb = cornerBottomPx.coerceAtLeast(0f)
        val changed = this.frozen != frozen || this.darkTheme != darkTheme ||
            cornerTop != ct || cornerBottom != cb
        if (!changed) return false
        this.frozen = frozen
        this.darkTheme = darkTheme
        cornerTop = ct
        cornerBottom = cb
        invalidateSelf()
        return true
    }

    override fun draw(canvas: Canvas) {
        if (!frozen || bounds.isEmpty) return
        val bmp = ensureBitmap()
        if (cornerTop <= 0f && cornerBottom <= 0f) {
            canvas.drawBitmap(bmp, null, bounds, paint)
            return
        }
        val maxCorner = minOf(bounds.width(), bounds.height()) / 2f
        val ct = cornerTop.coerceAtMost(maxCorner)
        val cb = cornerBottom.coerceAtMost(maxCorner)
        radii[0] = ct; radii[1] = ct; radii[2] = ct; radii[3] = ct
        radii[4] = cb; radii[5] = cb; radii[6] = cb; radii[7] = cb
        clipPath.reset()
        clipRect.set(bounds)
        clipPath.addRoundRect(clipRect, radii, Path.Direction.CW)
        val save = canvas.save()
        canvas.clipPath(clipPath)
        canvas.drawBitmap(bmp, null, bounds, paint)
        canvas.restoreToCount(save)
    }

    private fun ensureBitmap(): Bitmap {
        val cached = bitmap
        if (cached != null && !cached.isRecycled && bitmapDark == darkTheme) return cached
        if (cached != null && !cached.isRecycled) cached.recycle()
        val bmp = buildBitmap(darkTheme)
        bitmap = bmp
        bitmapDark = darkTheme
        return bmp
    }

    private fun buildBitmap(dark: Boolean): Bitmap {
        val w = 32
        val h = 24
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        val top = if (dark) 0xFF17191D.toInt() else 0xFFF7F8FA.toInt()
        val bottom = if (dark) 0xFF090A0C.toInt() else 0xFFEDEFF2.toInt()
        p.shader = LinearGradient(0f, 0f, 0f, h.toFloat(), top, bottom, Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), p)
        if (dark) {
            blob(c, p, w, h, 0.18f, 0.12f, 0.80f, 0x332A3445)
            blob(c, p, w, h, 0.86f, 0.30f, 0.70f, 0x221C3A5C)
            blob(c, p, w, h, 0.60f, 0.95f, 0.80f, 0x1A77624F)
            blob(c, p, w, h, 0.60f, 0.02f, 0.55f, 0x18FFFFFF)
        } else {
            blob(c, p, w, h, 0.16f, 0.10f, 0.78f, 0x99FFFFFF.toInt())
            blob(c, p, w, h, 0.88f, 0.28f, 0.66f, 0x445E7DA8)
            blob(c, p, w, h, 0.72f, 0.95f, 0.76f, 0x33D6C4B0)
            blob(c, p, w, h, 0.20f, 0.84f, 0.56f, 0x55FFFFFF)
        }
        return bmp
    }

    private fun blob(
        c: Canvas,
        p: Paint,
        w: Int,
        h: Int,
        cx: Float,
        cy: Float,
        r: Float,
        argb: Int,
    ) {
        val transparent = argb and 0x00FFFFFF
        val radius = (r * w).coerceAtLeast(1f)
        p.shader = RadialGradient(
            cx * w, cy * h, radius,
            intArrayOf(argb, transparent), floatArrayOf(0f, 1f),
            Shader.TileMode.CLAMP
        )
        c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), p)
    }

    override fun setAlpha(alpha: Int) {
        paint.alpha = alpha.coerceIn(0, 255)
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        paint.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    override fun onBoundsChange(bounds: Rect) {
        invalidateSelf()
    }
}