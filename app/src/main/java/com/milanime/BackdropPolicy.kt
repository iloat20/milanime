package com.milanime

enum class BackdropAction { APPLY, CLEAR, NONE }

/**
 * v0.9.129：候选栏原生 Backdrop 状态迁移规则。
 * 常见折叠候选栏（expanded=false）且当前未应用 Backdrop 时必须返回 NONE——旧实现每次按键
 * 都因 NativeBackdrop.isSupported() 调用一次 clear（unregister + setBackdropRenderEffect(null)），
 * 在支持液态玻璃的设备上给逐键热路径增加跨层原生调用。
 */
object BackdropPolicy {
    fun action(
        supported: Boolean,
        glassMode: Boolean,
        expanded: Boolean,
        hasCandidates: Boolean,
        radiusPx: Float,
        backdropApplied: Boolean
    ): BackdropAction {
        val want = supported && glassMode && expanded && hasCandidates && radiusPx > 0f
        return when {
            want -> BackdropAction.APPLY
            backdropApplied -> BackdropAction.CLEAR
            else -> BackdropAction.NONE
        }
    }
}
