//! 静态词典权重的定点对数概率编码（`log1p_milli_v1`）。
//!
//! 离线构建把原始词频 `w` 映射为 `q = round(1000 * ln(1 + max(0, w)))`，运行时
//! 直接以 `q / 1000` 作为自然对数分使用，热路径不再对 raw frequency 做 `ln` 或
//! 二次压缩。`.qj` 头部 reserved byte 0 的 bit0 标记本编码；旧 raw 词库会被拒绝加载，
//! 避免把原始词频误当对数概率。阈值以同一编码存储并随 [`STATIC_WEIGHT_ENCODING_VERSION`] 升级。

/// 与 `.qj` 头部标志、Rust 阈值表、Python `tools/build_qj_index.py` 同步的编码版本。
pub const STATIC_WEIGHT_ENCODING_VERSION: u32 = 1;
/// 定点缩放：1 nat = 1000 个单位，与词格整句 `log_prob * 1000` 保持一致。
pub const LOG_WEIGHT_SCALE: i64 = 1000;
pub const LOG_WEIGHT_SCALE_F64: f64 = 1000.0;

/// `.qj` header reserved byte 0 的标志位：slot.frequency 存的是定点对数概率。
pub const QJ_FLAG_LOG_WEIGHT: u8 = 0x01;

/// 原始词频 → 定点对数概率。与 Python 侧 `int(round(...))` 使用同一四舍五入规则。
#[inline]
pub fn encode_log_weight(raw_weight: i64) -> i64 {
    let raw = raw_weight.max(0) as f64;
    (((1.0 + raw).ln() * LOG_WEIGHT_SCALE_F64) + 0.5).floor() as i64
}

/// 定点对数概率 → 自然对数分（nats）。
#[inline]
pub fn log_score(weight: i64) -> f64 {
    weight.max(0) as f64 / LOG_WEIGHT_SCALE_F64
}

/// 定点对数概率 → 线性概率质量 `exp(q / 1000) = 1 + raw_weight`，仅用于归一化先验。
#[inline]
pub fn weight_mass(weight: i64) -> f64 {
    (weight.max(0) as f64 / LOG_WEIGHT_SCALE_F64).exp()
}

/// 原始词频阈值 → 定点对数阈值（构建期/测试期使用）。
#[inline]
pub fn threshold(raw_weight: i64) -> i64 {
    encode_log_weight(raw_weight)
}

/// 词频变换为约 `factor` 倍的等价比值，折算成对数域加法。
#[inline]
pub fn log_factor(factor: f64) -> i64 {
    (factor.max(1.0).ln() * LOG_WEIGHT_SCALE_F64).round() as i64
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn encoding_is_monotonic_and_roundtrips() {
        let mut prev = -1;
        for raw in [0, 1, 9, 100, 1000, 10_000, 400_000, 9_000_000] {
            let q = encode_log_weight(raw);
            assert!(q >= prev);
            prev = q;
            let back = (weight_mass(q) - 1.0).round() as i64;
            assert!((back - raw).abs() <= raw / 1000 + 1, "raw={raw} back={back}");
        }
        assert_eq!(log_score(0), 0.0);
        assert!((log_score(encode_log_weight(1000)) - 1001f64.ln()).abs() < 0.001);
    }
}
