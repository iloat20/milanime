package com.example.miniime

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.itshedimisawi.vitro.Glass
import io.github.itshedimisawi.vitro.glassBackdrop
import io.github.itshedimisawi.vitro.glassEffect
import io.github.itshedimisawi.vitro.glassEffectContainer
import io.github.itshedimisawi.vitro.rememberGlassBackdrop
import io.github.itshedimisawi.vitro.rememberGlassEffectState

/**
 * 设置页的 Vitro 液态玻璃预览卡（ComposeView 内使用）。
 * 背景是本组件自己的彩色渐变并标记为 glassBackdrop；Vitro 用 AGSL 着色器对背景做
 * 边缘折射、色散、高光与模糊（Android 13+ 完整效果，Android 12 用系统模糊近似，低版本自动退化）。
 * 说明：输入法窗口无法读取其背后的 App 像素，所以键盘本体仍使用透明窗口 + 自绘 Canvas 方案，
 * 这里仅把 Vitro 作为设置页的可见玻璃效果与可交互预览。
 */
@Composable
fun LiquidGlassPreview() {
    val backdrop = rememberGlassBackdrop()
    var taps by remember { mutableIntStateOf(0) }
    Box(
        Modifier
            .fillMaxWidth()
            .height(168.dp)
            .clip(RoundedCornerShape(22.dp))
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .glassBackdrop(backdrop)
                .background(
                    Brush.linearGradient(
                        listOf(
                            Color(0xFF3B82F6),
                            Color(0xFF8B5CF6),
                            Color(0xFFEC4899),
                            Color(0xFFF59E0B)
                        )
                    )
                )
        )
        Column(
            Modifier
                .align(Alignment.Center)
                .padding(horizontal = 14.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            val stateTitle = rememberGlassEffectState()
            BasicText(
                "Liquid Glass · Vitro",
                modifier = Modifier
                    .glassEffect(backdrop, Glass.Clear, state = stateTitle)
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                style = TextStyle(
                    color = stateTitle.contentColor,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold
                )
            )
            Row(
                Modifier.glassEffectContainer(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                val s1 = rememberGlassEffectState()
                val src1 = remember { MutableInteractionSource() }
                BasicText(
                    "点按 $taps",
                    modifier = Modifier
                        .glassEffect(backdrop, Glass.Regular.interactive(), state = s1, interactionSource = src1)
                        .clickable(src1, indication = null) { taps++ }
                        .padding(horizontal = 18.dp, vertical = 10.dp),
                    style = TextStyle(color = s1.contentColor, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                )
                val s2 = rememberGlassEffectState()
                BasicText(
                    "Clear",
                    modifier = Modifier
                        .glassEffect(backdrop, Glass.Clear, state = s2)
                        .padding(horizontal = 18.dp, vertical = 10.dp),
                    style = TextStyle(color = s2.contentColor, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                )
            }
        }
    }
}
