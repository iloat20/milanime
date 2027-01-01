package com.milanime

import android.app.Dialog
import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.IBinder
import android.util.Log
import android.graphics.Outline
import android.view.Gravity
import android.view.View
import android.view.Window
import android.view.ViewOutlineProvider
import android.view.WindowManager
import java.util.function.Consumer

/**
 * 键盘背后的「真·毛玻璃」：一块只盖住键盘卡片的子窗口（TYPE_APPLICATION_MEDIA）。
 *
 * 原理（公开 API，参考 CyIME / Xime 的做法）：
 * - 系统的 `Window.setBackgroundBlurRadius()` 按**窗口矩形**模糊它下面的内容；
 *   输入法主窗口在 Android 15+ 是全屏的，直接开会把整屏糊掉。
 * - `TYPE_APPLICATION_MEDIA` 是父窗口（输入法窗口）的子窗口，合成顺序在父窗口**之下**、
 *   App 之上。把它的大小设成键盘卡片的矩形，背景设成透明 + 上圆角，
 *   再开背景模糊 → 模糊只落在键盘这一块，键盘的文字和键帽仍然画在它上面的输入法主窗口里。
 * - 全部是公开 API：不需要权限、不截屏、不改系统设置。
 * - 系统关闭跨窗口模糊（省电模式等）时自动退回「清晰透明玻璃」。
 * - 打字期间保持配置的实时模糊半径不变，避免背景在清晰/模糊之间跳变。
 */
internal class GlassBlurWindow(
    private val context: Context,
    private val parentDecor: () -> View?,
) {
    private var dialog: Dialog? = null
    private var background: BlurWindowBackground? = null
    private var boundToken: IBinder? = null
    private var failedToken: IBinder? = null
    private val bounds = Rect()
    private var hasBounds = false
    private var radiusPx = 0
    private var cornerTopPx = 0f
    private var cornerBottomPx = 0f
    private var visible = false
    private var disposed = false

    private val appliedBounds = Rect()
    private var hasAppliedBounds = false
    /** 子窗口轮廓：统一圆角矩形（系统背景模糊按 Outline 的圆角半径裁剪，不支持仅顶部圆角）。 */
    private val outlineProvider = object : ViewOutlineProvider() {
        override fun getOutline(view: View, outline: Outline) {
            val w = view.width
            val h = view.height
            if (w <= 0 || h <= 0) {
                outline.setEmpty()
                return
            }
            val r = maxOf(cornerTopPx, cornerBottomPx).coerceAtMost(minOf(w, h) / 2f)
            outline.setRoundRect(0, 0, w, h, r)
        }
    }
    private var appliedRadius = -1
    private var appliedCorners: FloatArray? = null

    private var blurAvailable = false
    private var availabilityRegistered = false
    private var availabilityListener: Consumer<Boolean>? = null

    /**
     * 当前液态玻璃降级档位（v0.9.274）：帧耗时连续超预算时，除候选栏 AGSL 降级外，
     * 这里按档位收窄系统背景模糊半径（见 [GlassSettingsPolicy.degradedBlurRadiusPx]），
     * 降低跨窗口模糊的 GPU 开销；OFF 档仍保留收窄后的系统模糊，不做成完全不糊。
     */
    @Volatile
    var degradeLevel: GlassLevel = GlassLevel.NORMAL
        private set

    fun setDegradeLevel(level: GlassLevel) {
        if (degradeLevel == level) return
        degradeLevel = level
        if (visible) refresh()
    }

    /** 模糊层此刻是否真的生效（子窗口已显示且系统允许跨窗口模糊） */
    val isActive: Boolean
        get() = visible && blurAvailable && dialog?.isShowing == true

    fun configure(radiusPx: Int, cornerTopPx: Float, cornerBottomPx: Float) {
        val r = radiusPx.coerceAtLeast(0)
        val ct = cornerTopPx.coerceAtLeast(0f)
        val cb = cornerBottomPx.coerceAtLeast(0f)
        if (this.radiusPx == r && this.cornerTopPx == ct && this.cornerBottomPx == cb) return
        this.radiusPx = r
        this.cornerTopPx = ct
        this.cornerBottomPx = cb
        refresh()
    }

    fun setBounds(rect: Rect?) {
        val empty = rect == null || rect.isEmpty
        if (empty) {
            if (!hasBounds) return
            hasBounds = false
        } else {
            if (hasBounds && bounds == rect) return
            bounds.set(rect!!)
            hasBounds = true
        }
        refresh()
    }

    fun setVisible(v: Boolean) {
        if (visible == v) return
        visible = v
        if (!v) {
            failedToken = null
        }
        refresh()
    }

    fun dispose() {
        disposed = true
        visible = false
        unregisterAvailability()
        removeWindow()
    }

    private fun refresh() {
        if (disposed || !visible || radiusPx <= 0) {
            removeWindow()
            return
        }
        ensureAvailability()
        val rect = if (hasBounds) bounds else null
        val parent = parentDecor()
        val token = parent?.windowToken
        if (!blurAvailable || rect == null || parent == null || !parent.isAttachedToWindow || token == null) {
            removeWindow()
            return
        }
        if (token == failedToken) return
        if (dialog != null && boundToken != token) removeWindow()
        try {
            val d = dialog ?: createWindow(parent, token).also {
                dialog = it
                boundToken = token
            }
            val w = d.window ?: return
            apply(w, rect)
            if (!d.isShowing) {
                d.show()
                Log.i(
                    TAG,
                    "毛玻璃子窗口已显示 bounds=$rect radius=${GlassSettingsPolicy.degradedBlurRadiusPx(radiusPx, degradeLevel)}/$radiusPx"
                )
            }
        } catch (t: RuntimeException) {
            // 机型不允许子窗口时静默失败，回退透明玻璃
            failedToken = token
            removeWindow()
            Log.w(TAG, "毛玻璃子窗口不可用，回退透明玻璃", t)
        }
    }

    private fun ensureAvailability() {
        if (availabilityRegistered) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            blurAvailable = false
            return
        }
        try {
            val wm = context.getSystemService(WindowManager::class.java) ?: return
            blurAvailable = wm.isCrossWindowBlurEnabled
            val listener = Consumer<Boolean> { available ->
                val changed = blurAvailable != available
                blurAvailable = available
                if (changed) {
                    failedToken = null
                    refresh()
                }
            }
            wm.addCrossWindowBlurEnabledListener(context.mainExecutor, listener)
            availabilityListener = listener
            availabilityRegistered = true
        } catch (t: RuntimeException) {
            Log.w(TAG, "监听跨窗口模糊可用性失败", t)
        }
    }

    private fun unregisterAvailability() {
        val listener = availabilityListener ?: return
        availabilityListener = null
        availabilityRegistered = false
        blurAvailable = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                context.getSystemService(WindowManager::class.java)
                    ?.removeCrossWindowBlurEnabledListener(listener)
            } catch (_: RuntimeException) {
            }
        }
    }

    /**
     * 模糊子窗口背景：只提供轮廓，不画任何内容。
     * 系统按窗口背景 Drawable 的 Outline 决定背景模糊区域的圆角（Android 官方文档：
     * 圆角模糊区域需用带圆角的 ShapeDrawable 作为窗口背景）；GradientDrawable 的非均匀
     * cornerRadii 不会进入 Outline，因此这里显式输出统一圆角矩形 Outline。
     */
    private inner class BlurWindowBackground : Drawable() {
        private var topR = 0f
        private var bottomR = 0f

        fun setCorners(top: Float, bottom: Float) {
            topR = top
            bottomR = bottom
        }

        override fun draw(canvas: Canvas) = Unit

        override fun getOutline(outline: Outline) {
            val b = bounds
            if (b.isEmpty) {
                outline.setEmpty()
                return
            }
            val r = maxOf(topR, bottomR).coerceAtMost(minOf(b.width(), b.height()) / 2f)
            // 必须用统一圆角：系统 BackgroundBlurDrawable 以 Outline.getRadius() 裁剪模糊，
            // 仅顶部圆角的 Path 不会让模糊层变成圆角。底部圆角与屏幕圆角重合，视觉无感。
            outline.setRoundRect(b, r)
        }

        override fun setAlpha(alpha: Int) = Unit
        override fun setColorFilter(colorFilter: ColorFilter?) = Unit
        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSPARENT
    }

    private fun createWindow(parent: View, token: IBinder): Dialog {
        // View.getDisplay() 是 API 30(R) 引入；低版本直接用原 Context，不访问新方法
        val windowContext = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            parent.display?.let { context.createDisplayContext(it) } ?: context
        } else {
            context
        }
        // Theme_InputMethod：系统自带的浮动、透明、无标题、不压暗的窗口主题
        val child = Dialog(windowContext, android.R.style.Theme_InputMethod)
        child.setCancelable(false)
        child.setCanceledOnTouchOutside(false)
        val window = child.window!!
        window.requestFeature(Window.FEATURE_NO_TITLE)
        background = BlurWindowBackground().also { it.setCorners(cornerTopPx, cornerBottomPx) }
        window.setBackgroundDrawable(background)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
        }
        window.setDimAmount(0f)
        window.attributes = window.attributes.apply {
            type = WindowManager.LayoutParams.TYPE_APPLICATION_MEDIA
            this.token = token
            gravity = Gravity.TOP or Gravity.START
            flags = (flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED) and
                (WindowManager.LayoutParams.FLAG_DIM_BEHIND or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN).inv()
            format = PixelFormat.TRANSLUCENT
            windowAnimations = 0
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_UNCHANGED or
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                setFitInsetsTypes(0)
            }
        }
        window.decorView.setPadding(0, 0, 0, 0)
        window.decorView.outlineProvider = outlineProvider
        window.decorView.clipToOutline = true
        window.decorView.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        window.setContentView(View(windowContext))
        window.setWindowAnimations(0)
        return child
    }

    private fun apply(window: Window, rect: Rect) {
        if (!hasAppliedBounds || appliedBounds != rect) {
            window.attributes = window.attributes.apply {
                x = rect.left
                y = rect.top
                width = rect.width()
                height = rect.height()
            }
            appliedBounds.set(rect)
            hasAppliedBounds = true
            window.decorView.invalidateOutline()
        }
        val maxCorner = minOf(rect.width(), rect.height()) / 2f
        val ct = cornerTopPx.coerceAtMost(maxCorner)
        val cb = cornerBottomPx.coerceAtMost(maxCorner)
        val prev = appliedCorners
        val cornersChanged = prev == null || prev[0] != ct || prev[4] != cb
        if (cornersChanged) {
            val radii = floatArrayOf(ct, ct, ct, ct, cb, cb, cb, cb)
            background?.setCorners(ct, cb)
            window.decorView.invalidateOutline()
            appliedCorners = radii
        }
        val effective = GlassSettingsPolicy.degradedBlurRadiusPx(radiusPx, degradeLevel)
        if (appliedRadius != effective) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                window.setBackgroundBlurRadius(effective)
            }
            appliedRadius = effective
        }
    }

    private fun removeWindow() {
        val previous = dialog
        dialog = null
        background = null
        boundToken = null
        hasAppliedBounds = false
        appliedRadius = -1
        appliedCorners = null
        if (previous != null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                try {
                    previous.window?.setBackgroundBlurRadius(0)
                } catch (_: RuntimeException) {
                }
            }
            try {
                previous.dismiss()
            } catch (_: RuntimeException) {
            }
        }
    }

    private companion object {
        const val TAG = "milanime"
    }
}