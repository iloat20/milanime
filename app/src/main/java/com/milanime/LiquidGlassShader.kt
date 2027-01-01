package com.milanime

/**
 * AGSL 液态透镜着色器源码（SkSL runtime 风格，入口 `half4 main(float2 xy)`）。
 *
 * 说明：
 * - AGSL runtime 效果基于 SkSL，**不接受真正的 `#version` 预处理指令**（会编译失败），
 *   语言版本以头注释 `#version 100 es`（GLSL ES 1.0 兼容）标注，静态测试据此断言。
 * - 背景内容在进入本 shader 之前已经由系统 `RenderEffect.createBlurEffect` 模糊好；
 *   本 shader 只负责：圆角矩形 SDF 求法线 → 边缘窄带折射 → RGB 色散 → 菲涅尔边缘光
 *   → 镜面 sheen 高光 → 淡 tint。全程无分支，只用 step/smoothstep/clamp/mix/atan 类函数。
 * - 纯字符串常量，不引用 Android 类，便于在 JVM 单测里做静态断言。
 */
internal object LiquidGlassShader {
    const val UNIFORM_CONTENT = "content"
    const val UNIFORM_VIEW_SIZE = "viewSize"
    const val UNIFORM_CORNER_RADIUS = "cornerRadius"
    const val UNIFORM_EDGE_BAND = "edgeBand"
    const val UNIFORM_REFRACTION = "refraction"
    const val UNIFORM_DISPERSION = "dispersion"
    const val UNIFORM_FRESNEL = "fresnel"
    const val UNIFORM_SHEEN = "sheen"
    const val UNIFORM_TINT = "tint"

    /**
     * 默认冷白玻璃 tint；alpha 通道为整体混合权重（v0.9.276 修正：不再把 alpha 设成 0xFF）。
     * setColorUniform 会把 alpha 原样写进 uniform，0xFF 时 `mix(color, tint.rgb, 1.0)` 会把整个
     * backdrop 刷成不透明 #F5F7FF，模糊与折射全被盖住；改为约 8% 白的淡染色，保证玻璃通透。
     */
    const val TINT_COLOR = 0x14F5F7FF.toInt()

    val SOURCE: String = """
        // #version 100 es
        // Runtime entry point: half4 main(float2 xy).
        // "content" receives the backdrop already blurred by the system RenderEffect chain.
        uniform shader content;
        uniform float2 viewSize;
        uniform float cornerRadius;
        uniform float edgeBand;
        uniform float refraction;
        uniform float dispersion;
        uniform float fresnel;
        uniform float sheen;
        uniform half4 tint;

        // Signed distance to a rounded box centered at the origin.
        float sdRoundBox(float2 p, float2 halfSize, float r) {
            float2 q = abs(p) - halfSize + r;
            return min(max(q.x, q.y), 0.0) + length(max(q, 0.0)) - r;
        }

        // Outward surface normal from the rounded-box inner rectangle clamp.
        float2 boxNormal(float2 p, float2 halfSize, float r) {
            float2 inner = halfSize - r;
            float2 clamped = clamp(p, -inner, inner);
            float2 n = p - clamped;
            return normalize(n + 0.0001 * sign(n + 0.0001));
        }

        half4 main(float2 xy) {
            float2 halfSize = viewSize * 0.5;
            float2 p = xy - halfSize;
            float r = min(cornerRadius, min(halfSize.x, halfSize.y));
            float d = sdRoundBox(p, halfSize, r);
            float2 n = boxNormal(p, halfSize, r);

            // Edge band: 1 near the rounded boundary, 0 toward the panel interior.
            // Band width is passed in px (density-scaled from dp) instead of a fixed 14px.
            float bandWidth = max(edgeBand, 1.0);
            float band = 1.0 - smoothstep(0.0, bandWidth, -d);
            band = clamp(band, 0.0, 1.0);

            // Refraction: sample the blurred backdrop along the surface normal, strongest at the rim.
            float refrPx = bandWidth * 0.30 * refraction * band;
            float2 refr = n * refrPx;

            // Chromatic dispersion: R and B shift further than G.
            float disp = dispersion * 2.2;
            half3 base = half3(0.0);
            base.r = content.eval(xy + refr * (1.0 + disp)).r;
            base.g = content.eval(xy + refr).g;
            base.b = content.eval(xy + refr * (1.0 - disp)).b;

            // Fresnel grazing glow near the boundary + thin specular lip just inside the rim.
            float fres = pow(band, 2.0) * fresnel;
            float lip = (1.0 - smoothstep(0.0, 2.5, abs(d + 2.0))) * fresnel;

            // Diagonal glossy sheen across the upper part of the panel.
            float2 uv = xy / viewSize;
            float sheenAxis = abs(uv.x - 0.5 - 0.18 * (0.5 - uv.y));
            float sheenLine = (1.0 - smoothstep(0.0, 0.55, uv.y)) *
                (1.0 - smoothstep(0.15, 1.0, sheenAxis));
            sheenLine *= sheen;

            half3 highlight = half3(fres * 0.35 + lip * 0.22 + sheenLine * 0.5);
            half3 color = base + highlight;

            // Faint cold-white tint over the whole glass.
            color = mix(color, tint.rgb, tint.a);

            return half4(clamp(color, 0.0, 1.0), 1.0);
        }
    """.trimIndent()
}
