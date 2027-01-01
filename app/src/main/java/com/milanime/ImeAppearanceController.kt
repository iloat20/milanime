package com.milanime

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.DrawableWrapper
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.os.Build
import android.util.Log
import android.view.View
import android.view.Window
import android.view.WindowInsets
import android.view.WindowManager
import android.annotation.SuppressLint

/**
 * 外观与窗口避让协调器：从 [ImeService] 拆出的独立子系统。
 *
 * 负责：
 * 1. 深浅色模式（[setupGlass] / [darkTheme] / [glassEnabled]）与面板背景（[panelDrawable] / [applyAppearance]）；
 * 2. 真毛玻璃子窗口（[GlassBlurWindow]）的创建、定位、可见性与降级回退（[syncGlassBlur]）；
 * 3. 底部导航栏避让与 insets 动画门控（[bindInputView] / [updateBottomPadding]）；
 * 4. 设置页外观偏好广播的注册与销毁清理。
 */
class ImeAppearanceController(
    private val host: Host,
) {
    interface Host {
        val context: Context
        val destroyed: Boolean
        val inputView: ImeInputView?
        val imeWindow: Window?
        fun refreshCachedPrefs()
        fun setClipboardDarkMode(dark: Boolean)
        fun mainPost(block: () -> Unit)
        fun mainPostDelayed(block: () -> Unit, delayMs: Long)
        fun removeMainCallbacks(runnable: Runnable)
        fun logv(msg: () -> String)
    }

    /** 面板根容器与顶部发丝线，用于玻璃模式换色和底部避让改 padding */
    private var containerRef: View? = null
    private var hairRef: View? = null

    /** 是否处于透明玻璃外观：浅色液态玻璃与深色透明磨砂均走同一透明背板/模糊子窗口链路 */
    var glassEnabled: Boolean = true
        private set

    /** 当前是否为系统黑夜模式（跟随 Configuration.UI_MODE_NIGHT_YES） */
    var darkTheme: Boolean = false
        private set

    /** 键盘背后那层真毛玻璃（只盖键盘卡片的 TYPE_APPLICATION_MEDIA 子窗口），见 GlassBlurWindow */
    private var glassBlurWindow: GlassBlurWindow? = null

    /** 毛玻璃是否真的生效（决定面板画磨砂黑还是清晰透明玻璃） */
    private var glassBlurActive = false

    /** 窗口 navigationBars 底部 insets，和窗口实际重叠量一起决定底部避让 */
    private var navInset = 0

    /** Insets 动画期间挂起 padding 刷新，结束后补一次，避免每帧重排 */
    private var insetsGate = InsetsRefreshGate()

    /** 当前输入视图上的 Insets 动画观察器清理函数 */
    private var insetsAnimationCleanup: (() -> Unit)? = null

    /** 布局/窗口回调里复用坐标数组与矩形，避免窗口移动动画期间每帧分配 */
    private val tmpLoc = IntArray(2)
    private val glassBounds = Rect()
    private var decorBoundView: View? = null
    private var decorLayoutListener: View.OnLayoutChangeListener? = null

    private val syncGlassRunnable = Runnable { syncGlassBlur() }
    private var prefsReceiverRegistered = false

    /** 帧耗时降级档位变化时同步给毛玻璃子窗口（v0.9.274：按档位收窄系统模糊半径） */
    private val glassLevelListener = Runnable {
        glassBlurWindow?.setDegradeLevel(GlassPerfBridge.level)
    }

    init {
        GlassPerfBridge.addOnLevelChanged(glassLevelListener)
    }

    private val glassPrefsReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == ImeService.ACTION_GLASS_PREFS_CHANGED) {
                host.refreshCachedPrefs()
                applyAppearance()
            }
        }
    }

    /** 系统深浅色是否处于夜间模式 */
    fun systemNightMode(config: Configuration = host.context.resources.configuration): Boolean =
        (config.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    /** 注册外观偏好广播（仅本应用内、不导出）；重复调用安全。 */
    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    fun registerPrefsReceiver() {
        if (prefsReceiverRegistered) return
        try {
            val filter = IntentFilter(ImeService.ACTION_GLASS_PREFS_CHANGED)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                // Android 13+ 必须显式声明是否导出；偏好广播只在本应用内使用，不对外导出
                host.context.registerReceiver(glassPrefsReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                host.context.registerReceiver(glassPrefsReceiver, filter)
            }
            prefsReceiverRegistered = true
        } catch (_: Throwable) { }
    }

    /** 系统深浅色切换时刷新；返回是否发生了切换（调用方据此重绘输入视图）。 */
    fun onConfigurationChanged(newConfig: Configuration): Boolean {
        val night = systemNightMode(newConfig)
        if (night == darkTheme) return false
        setupGlass(night)
        applyAppearance()
        return true
    }

    /** 呼出/创建输入视图时同步系统深浅色并刷新整套外观。 */
    fun syncNightModeAndApply() {
        val night = systemNightMode()
        if (night != darkTheme) setupGlass(night)
        applyAppearance()
    }

    /** 当前面板容器（供服务在引擎未启动时取其 View 调度启动）。 */
    fun currentContainer(): View? = containerRef

    private fun panelColor(): Int {
        val style = GlassSettingsPolicy.panelStyle(
            isDark = darkTheme,
            opacityPercent = Prefs.bgOpacity(host.context),
            blurPx = Prefs.blurPx(host.context),
            blurAvailable = glassBlurActive,
        )
        return (style.alpha shl 24) or (style.baseRgb and 0x00FFFFFF)
    }

    /**
     * 面板背景：
     * - 真毛玻璃生效（glassBlurActive）→ 上圆角的磨砂玻璃板（半透明黑渐变，透出糊掉的背景）；
     * - 毛玻璃不可用 → 与参考输入法截图完全一致的实色 #060606 方底（无圆角、无渐变、无发丝线）。
     *
     * v0.9.270：深色玻璃面板去掉 0.8dp 的亮发丝描边——它在纯黑背景上会把顶部圆角勾成一条
     * 生硬的亮弧；改为三层由外向内逐渐变淡的柔边（[DARK_GLASS_RIM_OUTER]/[MID]/[INNER]），
     * 圆角半径逐层内缩保持同心，视觉上是参考图那种磨砂玻璃的柔和边缘。
     * v0.9.271：柔边仅在顶部（上边 + 顶部圆角，切到圆角与竖边相切处），左右两侧不画亮边。
     * v0.9.273：白天（浅色）透明磨砂也走同一套结构——顶部 19dp 圆角、半透明白背板、
     * 背后圆角裁剪真模糊、顶部白色柔边；不再退回方角实色白板。
     */
    private fun panelDrawable(): Drawable {
        val ctx = host.context
        val density = ctx.resources.displayMetrics.density
        val glass = glassEnabled
        // 透明磨砂（深/浅色一致）强制顶部圆角 19dp；只有实色回退才听设置项「开启键盘圆角」。
        val corners = glass || Prefs.corners(ctx)
        val r = if (corners) PANEL_CORNER_DP * density else 0f
        val base = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            if (glass) {
                val opacity = Prefs.bgOpacity(ctx)
                if (darkTheme) {
                    // 深色透明背板：#0E0F11 半透明暗罩 + 背后 GlassBlurWindow 真模糊。
                    // 模糊不可用时 panelStyle 给可读兜底不透明度，避免白字/玻璃键糊在背景上。
                    val fallbackAlpha = GlassSettingsPolicy.panelStyle(
                        isDark = true,
                        opacityPercent = opacity,
                        blurPx = Prefs.blurPx(ctx),
                        blurAvailable = glassBlurActive,
                    ).alpha
                    val topA = if (glassBlurActive) GlassSettingsPolicy.darkGlassTopAlpha(opacity) else fallbackAlpha
                    val botA = if (glassBlurActive) GlassSettingsPolicy.darkGlassBottomAlpha(opacity) else fallbackAlpha
                    colors = intArrayOf(
                        (topA shl 24) or KeyboardPalette.DARK_GLASS_PANEL_RGB,
                        (botA shl 24) or KeyboardPalette.DARK_GLASS_PANEL_RGB,
                    )
                    orientation = GradientDrawable.Orientation.TOP_BOTTOM
                } else {
                    // 浅色半透明磨砂面板：#F8F8F8 白罩 + 背后真模糊；模糊不可用时抬到可读浅底兜底。
                    val topA = GlassSettingsPolicy.lightGlassTopAlpha(opacity, glassBlurActive)
                    val botA = GlassSettingsPolicy.lightGlassBottomAlpha(opacity, glassBlurActive)
                    colors = intArrayOf(
                        (topA shl 24) or KeyboardPalette.LIGHT_PLATTER_RGB,
                        (botA shl 24) or KeyboardPalette.LIGHT_PLATTER_RGB,
                    )
                    orientation = GradientDrawable.Orientation.TOP_BOTTOM
                }
            } else {
                setColor(panelColor())
            }
        }
        if (!glass || r <= 0f) return base
        // 柔边配色随深浅色切换：深色是极淡的白，浅色是顶部白色高光（三层同心、由外向内渐淡）
        val rimSpecs = if (darkTheme) arrayOf(
            // insetBaseDp, strokeDp, color
            Triple(0f, 0.6f, KeyboardPalette.DARK_GLASS_RIM_OUTER),
            Triple(0.8f, 0.9f, KeyboardPalette.DARK_GLASS_RIM_MID),
            Triple(1.8f, 1.4f, KeyboardPalette.DARK_GLASS_RIM_INNER),
        ) else arrayOf(
            Triple(0f, 0.6f, KeyboardPalette.LIGHT_GLASS_RIM_OUTER),
            Triple(0.8f, 0.9f, KeyboardPalette.LIGHT_GLASS_RIM_MID),
            Triple(1.8f, 1.4f, KeyboardPalette.LIGHT_GLASS_RIM_INNER),
        )
        val rimLayers = arrayOfNulls<Drawable>(rimSpecs.size)
        rimSpecs.forEachIndexed { i, (insetDp, strokeDp, color) ->
            val inset = (insetDp * density).toInt()
            val rr = (r - inset).coerceAtLeast(0f)
            rimLayers[i] = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(0x00000000)
                cornerRadii = floatArrayOf(rr, rr, rr, rr, 0f, 0f, 0f, 0f)
                setStroke((strokeDp * density).toInt().coerceAtLeast(1), color)
            }
        }
        val rim = LayerDrawable(rimLayers).apply {
            rimSpecs.forEachIndexed { i, (insetDp, _, _) ->
                val inset = (insetDp * density).toInt()
                if (inset > 0) setLayerInset(i, inset, inset, inset, inset)
            }
        }
        // v0.9.271：柔边只保留在顶部（上边 + 顶部两圆角），左右两侧与底部不再画亮边。
        return LayerDrawable(arrayOf(base, TopOnlyDrawable(rim, r)))
    }

    /** 透明度 / 圆角 / 模糊强度变化后刷新面板外观（返回输入法时调用） */
    fun applyAppearance() {
        val ctx = host.context
        val glass = glassEnabled
        host.inputView?.setDarkTheme(darkTheme)
        containerRef?.background = panelDrawable()
        hairRef?.setBackgroundColor(0x00000000)
        host.inputView?.setGlassMode(glass)
        host.inputView?.setGlassOpacity(Prefs.bgOpacity(ctx))
        host.inputView?.setBackdropBlur(GlassSettingsPolicy.blurRadiusPx(Prefs.blurPx(ctx)))
        syncGlassBlur()
        host.setClipboardDarkMode(darkTheme)
    }

    /**
     * 透明液态玻璃：面板与键帽都是半透明玻璃体，背后 App 清晰透出来。
     *
     * 这里刻意**不用**系统的窗口模糊（FLAG_BLUR_BEHIND / setBackgroundBlurRadius）：
     * 这两个 API 按整个输入法窗口计算，而 Android 15+ 的输入法窗口铺满全屏，
     * 一开就会把键盘上方整块屏幕一起糊掉。宁可要清晰的玻璃，也不要整屏起雾。
     */
    private fun setupGlass(night: Boolean = systemNightMode()) {
        darkTheme = night
        // v0.9.268：深色与浅色都走透明玻璃外观（透明背板 + 半透明键帽 + 背后毛玻璃）；
        // 具体配色由 KeyboardView/CandidateBar 按 darkTheme 选择，不再在深色下退回实色底板。
        glassEnabled = true
        // 关键三件套：窗口本身必须是「透明格式 + 透明背景 + 不压暗」，否则面板再怎么半透明，
        // 底下也只是一块系统给的不透明窗口底，看不到 App。
        val win = host.imeWindow
        if (win != null) {
            try {
                win.setFormat(PixelFormat.TRANSLUCENT)
                win.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                win.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
                val lp = win.attributes
                lp.dimAmount = 0f
                win.attributes = lp
            } catch (t: Throwable) {
                Log.w(TAG, "设置透明窗口失败", t)
            }
        }
        glassBlurActive = false
        host.logv { "透明玻璃面板，准备毛玻璃子窗口" }
    }

    /**
     * 真·毛玻璃：在输入法窗口下面挂一块只盖住键盘卡片的子窗口（TYPE_APPLICATION_MEDIA），
     * 对它调 setBackgroundBlurRadius。模糊只落在这块矩形里，键盘上方完全不受影响。
     * 深浅色都走这条路径；模糊强度为 0、系统不支持或被帧时间降级时回退半透明暗底。
     * 细节与兜底见 GlassBlurWindow。
     */
    fun syncGlassBlur() {
        val ctx = host.context
        val blurPx = Prefs.blurPx(ctx)
        // 深色透明磨砂与浅色液态玻璃共用毛玻璃子窗口；系统不支持或模糊为 0 时走半透明暗底兜底。
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || blurPx <= 0) {
            glassBlurWindow?.setVisible(false)
            glassBlurActive = false
            return
        }
        val container = containerRef ?: return
        if (container.width <= 0 || container.height <= 0 || !container.isAttachedToWindow) return
        // 输入法主窗口是全屏的，取容器（键盘卡片）在窗口坐标系里的矩形
        val loc = tmpLoc
        container.getLocationInWindow(loc)
        val bounds = glassBounds
        bounds.set(loc[0], loc[1], loc[0] + container.width, loc[1] + container.height)
        // 防御：万一容器被拉成全屏（高度接近屏幕），宁可不开模糊也不整屏糊
        if (bounds.height() >= ctx.resources.displayMetrics.heightPixels * 3 / 5) {
            glassBlurWindow?.setVisible(false)
            if (glassBlurActive) {
                glassBlurActive = false
                applyAppearance()
            }
            return
        }
        val blur = glassBlurWindow ?: GlassBlurWindow(ctx) { host.imeWindow?.decorView }
            .also { glassBlurWindow = it }
        // v0.9.273：深浅色都用 19dp 顶部圆角裁剪模糊区域，避免圆角外露出方形模糊块。
        blur.configure(
            radiusPx = GlassSettingsPolicy.blurRadiusPx(blurPx).toInt(),
            cornerTopPx = PANEL_CORNER_DP * ctx.resources.displayMetrics.density,
            cornerBottomPx = 0f
        )
        blur.setDegradeLevel(GlassPerfBridge.level)
        blur.setBounds(bounds)
        blur.setVisible(true)
        val active = blur.isActive
        if (active != glassBlurActive) {
            glassBlurActive = active
            host.logv { "毛玻璃子窗口 active=$active bounds=$bounds" }
            applyAppearance()
        }
    }

    /** 键盘显示后延迟同步一次毛玻璃子窗口（此时窗口 token 才可用）。 */
    fun scheduleGlassSync(delayMs: Long) {
        host.removeMainCallbacks(syncGlassRunnable)
        host.mainPostDelayed({ syncGlassBlur() }, delayMs)
    }

    /** 键盘隐藏时取消待执行的毛玻璃同步。 */
    fun cancelGlassSync() {
        host.removeMainCallbacks(syncGlassRunnable)
    }

    /** 键盘隐藏：先隐藏模糊子窗口，再复位生效标记并刷新面板为实色/半透明兜底。 */
    fun onWindowHidden() {
        glassBlurWindow?.setVisible(false)
        if (glassBlurActive) {
            glassBlurActive = false
            applyAppearance()
        }
    }

    /**
     * Insets 动画中先挂起 padding 刷新，避免每帧 setPadding 触发输入视图重排；
     * 动画结束后由回调补一次最终刷新。
     */
    fun refreshBottomPaddingIfIdle() {
        val gate = insetsGate
        if (gate.onInsetsApply()) updateBottomPadding()
    }

    /**
     * 底部导航栏避让：取「窗口底边与屏幕底边的重叠量」和「窗口 navigationBars insets」的较大值。
     * 二者都是 0 说明系统已经把输入法窗口抬到导航栏之上（例如 ColorOS 的键盘抬高），此时不加任何内边距。
     */
    fun updateBottomPadding() {
        val ctx = host.context
        val container = containerRef ?: return
        val decor = host.imeWindow?.decorView
        var overlap = 0
        if (decor != null && decor.height > 0 && decor.isAttachedToWindow) {
            val loc = tmpLoc
            decor.getLocationOnScreen(loc)
            val windowBottom = loc[1] + decor.height
            val screenBottom = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                ctx.getSystemService(WindowManager::class.java)?.currentWindowMetrics?.bounds?.bottom ?: 0
            } else {
                @Suppress("DEPRECATION")
                ctx.resources.displayMetrics.heightPixels
            }
            if (screenBottom > 0) overlap = (screenBottom - windowBottom).coerceAtLeast(0)
        }
        // 系统导航栏高度（忽略可见性）：窗口是全屏时视图 inset 可能拿不到，这里直接读 WindowMetrics
        val sysNav = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            ctx.getSystemService(WindowManager::class.java)
                ?.currentWindowMetrics
                ?.windowInsets
                ?.getInsetsIgnoringVisibility(WindowInsets.Type.navigationBars())
                ?.bottom ?: 0
        } else {
            navInset
        }
        // 系统资源里的导航栏高度：部分 ROM（ColorOS）上输入法窗口的 windowInsets 恒为 0，
        // 只能靠这个资源值让最后一排键避开三键导航的返回 / 隐藏键盘图标。
        val navRes = legacyNavigationBarHeightPx()
        val lift = (LIFT_DP * ctx.resources.displayMetrics.density).toInt()
        val pad = bottomPaddingPx(overlap, navInset, sysNav, navRes, lift)
        if (container.paddingBottom != pad) {
            container.setPadding(0, 0, 0, pad)
            host.logv { "底部避让 overlap=$overlap inset=$navInset sysNav=$sysNav navRes=$navRes -> padding=$pad" }
        }
    }

    /**
     * 系统导航栏高度资源兜底：部分 ROM（ColorOS）上输入法窗口的 windowInsets 恒为 0，
     * 只能读取框架资源 `navigation_bar_height` 让最后一排键避开三键导航。该读取仅作无 inset 时的兜底，
     * 正常路径仍优先使用 WindowInsets/WindowMetrics，因此在此局部抑制内部资源与反射 API 的 Lint 提示。
     */
    @SuppressLint("DiscouragedApi", "InternalInsetResource")
    private fun legacyNavigationBarHeightPx(): Int {
        val res = host.context.resources
        val id = res.getIdentifier("navigation_bar_height", "dimen", "android")
        return if (id > 0) res.getDimensionPixelSize(id) else (32f * res.displayMetrics.density).toInt()
    }

    /**
     * 输入视图重建前清理旧的 insets 动画观察器与 decor 布局监听，避免旧面板仍持有监听。
     */
    fun resetDecorBindings() {
        insetAnimationCleanup()
        decorLayoutListener?.let { decorBoundView?.removeOnLayoutChangeListener(it) }
        decorBoundView = null
        decorLayoutListener = null
    }

    private fun insetAnimationCleanup() {
        insetsAnimationCleanup?.invoke()
        insetsAnimationCleanup = null
    }

    /** 兜底切换到 SafeInputView 时仅更新面板容器引用。 */
    fun setContainer(view: View) {
        containerRef = view
    }

    /**
     * 绑定新创建的输入视图：设置面板容器、初始化深浅色与外观、安装 insets/布局监听并同步毛玻璃子窗口。
     * 底部避让：监听系统 insets 与窗口实际重叠，只补真正需要的高度。
     * 动画进行中不在 onProgress 里改 padding，统一推迟到动画结束后的最终 Insets 再刷新一次。
     */
    fun bindInputView(input: ImeInputView) {
        containerRef = input
        hairRef = null
        setupGlass()
        input.setGlassMode(glassEnabled)
        applyAppearance()

        val gate = InsetsRefreshGate()
        insetsGate = gate
        input.setOnApplyWindowInsetsListener { _, insets ->
            if (gate !== insetsGate) return@setOnApplyWindowInsetsListener insets
            navInset = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                insets.getInsets(WindowInsets.Type.navigationBars()).bottom
            } else {
                @Suppress("DEPRECATION")
                insets.systemWindowInsetBottom
            }
            refreshBottomPaddingIfIdle()
            insets
        }
        insetsAnimationCleanup = ImeInsetsAnimationCompat.install(
            view = input,
            gate = gate,
            isCurrent = { gate === insetsGate },
            onFinished = {
                input.post {
                    if (!host.destroyed && gate === insetsGate && containerRef === input && input.isAttachedToWindow) {
                        updateBottomPadding()
                    }
                }
            }
        )
        input.requestApplyInsets()
        input.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or0, ob ->
            if (l != ol || t != ot || r != or0 || b != ob) {
                host.removeMainCallbacks(syncGlassRunnable)
                host.mainPost { syncGlassBlur() }
            }
        }
        input.post(syncGlassRunnable)
        // 系统抬高键盘会重新布局输入法窗口：窗口位置/尺寸一变就重算底部避让
        val decor = host.imeWindow?.decorView
        if (decor != null && decorBoundView !== decor) {
            decorBoundView = decor
            val listener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                refreshBottomPaddingIfIdle()
            }
            decorLayoutListener = listener
            decor.addOnLayoutChangeListener(listener)
        }
    }

    /** 销毁：注销偏好广播、释放毛玻璃子窗口与监听。 */
    fun dispose() {
        GlassPerfBridge.removeOnLevelChanged(glassLevelListener)
        if (prefsReceiverRegistered) {
            try { host.context.unregisterReceiver(glassPrefsReceiver) } catch (_: Throwable) { }
            prefsReceiverRegistered = false
        }
        glassBlurWindow?.dispose()
        glassBlurWindow = null
        resetDecorBindings()
        containerRef = null
        hairRef = null
        glassBlurActive = false
    }

    private companion object {
        const val TAG = "milanime"
        val COLOR_PANEL_SOLID = 0xFF060606.toInt()
        const val LIFT_DP = 20f
        const val PANEL_CORNER_DP = 19f
    }
}

/** 只绘制顶部 [clipHeightPx] 高度内的内容：用于让柔边只出现在键盘上沿与顶部两角。 */
private class TopOnlyDrawable(
    drawable: Drawable,
    private val clipHeightPx: Float,
) : DrawableWrapper(drawable) {
    override fun draw(canvas: Canvas) {
        val b = bounds
        if (b.isEmpty || clipHeightPx <= 0f) return
        val save = canvas.save()
        canvas.clipRect(b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.top + clipHeightPx)
        super.draw(canvas)
        canvas.restoreToCount(save)
    }
}
