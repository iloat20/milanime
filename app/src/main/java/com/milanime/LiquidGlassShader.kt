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
    const val UNIFORM_LENS_MAGNIFY = "lensMagnify"
    const val UNIFORM_TOUCH_POINT = "touchPoint"
    const val UNIFORM_TOUCH_STRENGTH = "touchStrength"
    const val UNIFORM_TINT = "tint"

    /**
     * 默认冷白玻璃 tint；alpha 通道为整体混合权重（v0.9.276 修正：不再把 alpha 设成 0xFF）。
     * setColorUniform 会把 alpha 原样写进 uniform，0xFF 时 `mix(color, tint.rgb, 1.0)` 会把整个
     * backdrop 刷成不透明 #F5F7FF，模糊与折射全被盖住；改为约 8% 白的淡染色，保证玻璃通透。
     */
    const val TINT_COLOR = 0x14F5F7FF.toInt()

    /**
     * v0.9.285：tint 在 AGSL 里声明为普通 half4（未带 layout(color)），必须用
     * setFloatUniform(r,g,b,a) 写入；此前误用 setColorUniform，Android 13+ 直接抛
     * IllegalArgumentException（"attempting to set a color uniform using the non-color
     * specific APIs: tint"），导致预热与建链全部失败、液态透镜一直静默退回纯模糊。
     */
    val TINT_R: Float = ((TINT_COLOR ushr 16) and 0xFF) / 255f
    val TINT_G: Float = ((TINT_COLOR ushr 8) and 0xFF) / 255f
    val TINT_B: Float = (TINT_COLOR and 0xFF) / 255f
    val TINT_A: Float = ((TINT_COLOR ushr 24) and 0xFF) / 255f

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
        uniform float lensMagnify;
        uniform float2 touchPoint;
        uniform float touchStrength;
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

            // Refraction: 边缘最强、向内部二次衰减的折射剖面（v0.9.277）。
            // band^2 让折射集中在真实玻璃边缘，内部不像整体偏移那样被拖歪。
            float bandProfile = band * band;
            float refrPx = bandWidth * 0.30 * refraction * bandProfile;
            float2 refr = n * refrPx;

            // Convex lens magnification: 采样点向中心轻微收拢（zoom < 1 即放大），边缘更强，
            // 生成厚玻璃边缘的压缩 + 中心放大的真实透镜感（取代纯法线平移）。
            float zoom = 1.0 - lensMagnify * refraction * (0.35 + 0.65 * band);
            float2 src = halfSize + p * zoom + refr;
            float2 delta = src - xy;

            // Chromatic dispersion: R and B shift further than G.
            float disp = dispersion * 2.2;
            half3 base = half3(0.0);
            base.r = content.eval(xy + delta * (1.0 + disp)).r;
            base.g = content.eval(src).g;
            base.b = content.eval(xy + delta * (1.0 - disp)).b;

            // Fresnel grazing glow near the boundary + thin specular lip just inside the rim.
            float fres = pow(band, 2.0) * fresnel;
            float lip = (1.0 - smoothstep(0.0, 2.5, abs(d + 2.0))) * fresnel;

            // Diagonal glossy sheen across the upper part of the panel.
            float2 uv = xy / viewSize;
            float sheenAxis = abs(uv.x - 0.5 - 0.18 * (0.5 - uv.y));
            float sheenLine = (1.0 - smoothstep(0.0, 0.55, uv.y)) *
                (1.0 - smoothstep(0.15, 1.0, sheenAxis));
            sheenLine *= sheen;

            // Interactive touch specular（v0.9.278）：触点在玻璃表面留下跟随的柔光斑，
            // 整块玻璃连续受光（不是单格裁剪光斑）；由 RuntimeShader uniform 实时驱动，
            // 更新 uniform 不重建 RenderEffect / 渲染链。touchStrength=0 时完全不参与。
            float touchDist = length(uv - touchPoint);
            float touchSpot = (1.0 - smoothstep(0.0, 0.42, touchDist)) * touchStrength;
            touchSpot = touchSpot * touchSpot;

            half3 highlight = half3(fres * 0.35 + lip * 0.22 + sheenLine * 0.5 + touchSpot * 0.35);
            half3 color = base + highlight;

            // Adaptive tint（v0.9.277）：按背景亮度决定混白量 —— 背景越亮多压一点白，
            // 深色候选字保持对比；背景越暗越通透。只复用已采到的 base，不增加采样次数。
            half lum = dot(base, half3(0.299, 0.587, 0.114));
            float adapt = smoothstep(0.30, 0.85, float(lum));
            float tintA = clamp(tint.a * mix(0.65, 1.45, adapt), 0.0, 1.0);
            color = mix(color, tint.rgb, tintA);

            return half4(clamp(color, 0.0, 1.0), 1.0);
        }
    """.trimIndent()
}
