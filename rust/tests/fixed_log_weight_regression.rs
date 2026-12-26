//! v0.9.207：静态权重定点对数概率（log1p_milli_v1）契约回归。
use msime_engine::weight_codec::{
    encode_log_weight, log_score, threshold, weight_mass, LOG_WEIGHT_SCALE,
    QJ_FLAG_LOG_WEIGHT, STATIC_WEIGHT_ENCODING_VERSION,
};

#[test]
fn fixed_point_log_weight_contract_and_roundtrip() {
    assert_eq!(STATIC_WEIGHT_ENCODING_VERSION, 1);
    assert_eq!(LOG_WEIGHT_SCALE, 1000);
    assert_eq!(QJ_FLAG_LOG_WEIGHT, 0x01);
    assert_eq!(encode_log_weight(0), 0);
    assert_eq!(encode_log_weight(1), 693);
    assert_eq!(threshold(1_000), 6909);
    assert_eq!(threshold(600), 6399);
    assert_eq!(threshold(50), 3932);
    let q = encode_log_weight(400_000);
    assert_eq!(q, 12899);
    assert!((log_score(q) - 400_001f64.ln()).abs() < 0.0005);
    let back = (weight_mass(q) - 1.0).round() as i64;
    assert!((back - 400_000).abs() <= 401);
}

#[test]
fn candidate_ranker_uses_stored_fixed_log_score_without_second_ln() {
    let q = encode_log_weight(9_999);
    assert!((milanime::candidate_ranker::static_log_score(q) - q as f64 / 1000.0).abs() < 1e-12);
    // 先验质量与迁移前 1+raw_weight 一致（千分之一精度内）。
    assert!((milanime::candidate_ranker::static_prior_mass(q) - 10_000.0).abs() < 10.0);
    // 对数域中固定差值即固定概率比，不随基础频率二次压缩。
    let a = encode_log_weight(1_000);
    let b = encode_log_weight(9_000);
    let d1 = milanime::candidate_ranker::static_log_score(b)
        - milanime::candidate_ranker::static_log_score(a);
    let c = encode_log_weight(100_000);
    let d = encode_log_weight(900_000);
    let d2 = milanime::candidate_ranker::static_log_score(d)
        - milanime::candidate_ranker::static_log_score(c);
    assert!((d1 - 9f64.ln()).abs() < 0.002);
    assert!((d2 - 9f64.ln()).abs() < 0.002);
    assert!((d1 - d2).abs() < 0.002);
}
