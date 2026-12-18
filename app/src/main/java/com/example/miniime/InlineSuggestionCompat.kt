package com.example.miniime

import android.content.Context
import android.os.Build
import android.util.Size
import android.view.inputmethod.InlineSuggestion
import android.view.inputmethod.InlineSuggestionsRequest
import android.view.inputmethod.InlineSuggestionsResponse
import android.widget.inline.InlineContentView
import android.widget.inline.InlinePresentationSpec
import java.util.concurrent.Executor

/**
 * Android 11+ 内联自动填充建议兼容层。
 *
 * MiniIME 只负责向系统请求内联建议并承载自动填充服务返回的 InlineContentView；
 * 建议文本/密码内容由系统自动填充服务提供，IME 本身不读取、不记录、不联网。
 * API < 30 返回 null/false，不影响原有输入链路。
 */
internal object InlineSuggestionCompat {
    /** 性能与候选栏空间约束：最多请求 5 个内联建议 */
    const val MAX_SUGGESTIONS = 5

    const val CHIP_MIN_WIDTH_DP = 64f
    const val CHIP_MAX_WIDTH_DP = 150f
    const val CHIP_HEIGHT_DP = 30f

    @Suppress("NewApi")
    fun buildRequest(density: Float): InlineSuggestionsRequest? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        return try {
            val w = density.coerceAtLeast(1f)
            val minSize = Size((CHIP_MIN_WIDTH_DP * w).toInt(), (CHIP_HEIGHT_DP * w).toInt())
            val maxSize = Size((CHIP_MAX_WIDTH_DP * w).toInt(), (CHIP_HEIGHT_DP * w).toInt())
            val spec = InlinePresentationSpec.Builder(minSize, maxSize).build()
            InlineSuggestionsRequest.Builder(listOf(spec))
                .setMaxSuggestionCount(MAX_SUGGESTIONS)
                .build()
        } catch (_: Throwable) {
            null
        }
    }

    @Suppress("NewApi")
    fun suggestionsOf(response: InlineSuggestionsResponse): List<InlineSuggestion> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return emptyList()
        return try {
            response.inlineSuggestions.take(MAX_SUGGESTIONS)
        } catch (_: Throwable) {
            emptyList()
        }
    }

    /** 在 IME 主线程上下文里膨胀系统返回的建议芯片；回调切回 [executor]。 */
    @Suppress("NewApi")
    fun inflate(
        context: Context,
        suggestion: InlineSuggestion,
        executor: Executor,
        onView: (InlineContentView) -> Unit,
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        try {
            val density = context.resources.displayMetrics.density.coerceAtLeast(1f)
            val size = suggestion.info.inlinePresentationSpec?.maxSize
                ?: Size((CHIP_MAX_WIDTH_DP * density).toInt(), (CHIP_HEIGHT_DP * density).toInt())
            suggestion.inflate(context, size, executor) { view -> onView(view) }
        } catch (_: Throwable) {
        }
    }
}
