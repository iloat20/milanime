//! 候选生成/重排/空闲整句重排的集中策略参数。
//!
//! 这些阈值原先散落在 `engine.rs` 热路径中；集中到 `CandidatePolicy` 后，
//! 调整策略只需改这里并由单元测试校验预算不变量，减少“魔法数字”漂移。

use msime_engine::fuzzy_rule;

#[derive(Debug, Clone, Copy)]
pub(crate) struct CandidatePolicy {
    /// 单次 pushKey / 展示快照硬上限
    pub max_candidates: usize,
    /// 硬分层前从引擎收集的候选池上限
    pub pool_limit: usize,
    /// 完整单音节输入下重切双音节词的最低词频
    pub min_single_syllable_resplit_weight: i64,
    /// 混合输入（完整音节 + 末尾声母）补全词最低词频
    pub min_mixed_initial_completion_weight: i64,
    /// 混合输入二字节词兜底最低词频
    pub min_mixed_initial_two_char_weight: i64,
    /// 混合输入二字节词配额
    pub mixed_initial_two_char_quota: usize,
    /// 完整词典命中最低词频（已编码为定点对数概率）
    pub min_full_dictionary_hit_weight: i64,
    /// 当前策略阈值对应的 `.qj` 静态权重编码版本，必须与引擎/构建脚本一致
    pub weight_encoding_version: u32,
    /// 默认全拼模糊音位掩码：默认 10 组开启（zh/z、ch/c、sh/s、r/l、an/ang、en/eng、in/ing、ian/iang、uan/uang、un/ong；v0.9.228 取消 n/l，v0.9.229 取消 f/h）
    pub fuzzy_rules: u32,
}

pub(crate) const PRODUCTION_POLICY: CandidatePolicy = CandidatePolicy {
    max_candidates: 40,
    pool_limit: 96,
    // v0.9.207：以下阈值随 `log1p_milli_v1` 一起编码；括号内为迁移前 raw 词频。
    // 单音节重切：raw 1,000 → q 6909
    min_single_syllable_resplit_weight: 6909,
    // 混合补全：raw 600 → q 6399
    min_mixed_initial_completion_weight: 6399,
    // 混合两字兜底：raw 50 → q 3932
    min_mixed_initial_two_char_weight: 3932,
    mixed_initial_two_char_quota: 24,
    // 完整词典命中：raw 1,000 → q 6909
    min_full_dictionary_hit_weight: 6909,
    weight_encoding_version: msime_engine::weight_codec::STATIC_WEIGHT_ENCODING_VERSION,
    fuzzy_rules: fuzzy_rule::Z_ZH
        | fuzzy_rule::C_CH
        | fuzzy_rule::S_SH
        | fuzzy_rule::R_L
        | fuzzy_rule::AN_ANG
        | fuzzy_rule::EN_ENG
        | fuzzy_rule::IN_ING
        | fuzzy_rule::IAN_IANG
        | fuzzy_rule::UAN_UANG
        | fuzzy_rule::UN_ONG,
};

pub(crate) const MAX_CANDIDATES: usize = PRODUCTION_POLICY.max_candidates;
pub(crate) const MIN_SINGLE_SYLLABLE_RESPLIT_WEIGHT: i64 =
    PRODUCTION_POLICY.min_single_syllable_resplit_weight;
pub(crate) const MIN_MIXED_INITIAL_COMPLETION_WEIGHT: i64 =
    PRODUCTION_POLICY.min_mixed_initial_completion_weight;
pub(crate) const MIN_MIXED_INITIAL_TWO_CHAR_WEIGHT: i64 =
    PRODUCTION_POLICY.min_mixed_initial_two_char_weight;
pub(crate) const MIXED_INITIAL_TWO_CHAR_QUOTA: usize =
    PRODUCTION_POLICY.mixed_initial_two_char_quota;
pub(crate) const MIN_FULL_DICTIONARY_HIT_WEIGHT: i64 =
    PRODUCTION_POLICY.min_full_dictionary_hit_weight;
pub(crate) const CANDIDATE_POOL_LIMIT: usize = PRODUCTION_POLICY.pool_limit;
pub(crate) const FUZZY_RULES: u32 = PRODUCTION_POLICY.fuzzy_rules;

/// 空闲整句重排调度参数（Kotlin 侧只轮询，不再保留多组定时任务）
pub const RESCORE_DEBOUNCE_MS: u64 = 80;
pub const RESCORE_POLL_INTERVAL_MS: u64 = 20;
pub const RESCORE_MAX_WAIT_MS: u64 = 6_000;

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn production_policy_budget_invariants() {
        let p = PRODUCTION_POLICY;
        assert!(p.max_candidates >= 20 && p.max_candidates <= p.pool_limit);
        assert!(p.pool_limit <= 128, "候选池过大会拖慢单键热路径");
        assert!(p.mixed_initial_two_char_quota < p.max_candidates);
        assert!(p.min_mixed_initial_completion_weight > 0);
        assert!(p.min_mixed_initial_two_char_weight > 0);
        assert!(p.min_full_dictionary_hit_weight > 0);
        assert_eq!(
            p.weight_encoding_version,
            msime_engine::weight_codec::STATIC_WEIGHT_ENCODING_VERSION,
            "阈值编码版本必须与 .qj 权重编码同步",
        );
        let q = msime_engine::weight_codec::threshold;
        assert_eq!(p.min_single_syllable_resplit_weight, q(1_000));
        assert_eq!(p.min_mixed_initial_completion_weight, q(600));
        assert_eq!(p.min_mixed_initial_two_char_weight, q(50));
        assert_eq!(p.min_full_dictionary_hit_weight, q(1_000));
        assert_eq!(
            p.fuzzy_rules,
            fuzzy_rule::ALL & !fuzzy_rule::N_L & !fuzzy_rule::F_H,
            "默认必须精确开启 10 组模糊音（v0.9.228 取消 n/l，v0.9.229 取消 f/h）",
        );
        assert!(RESCORE_DEBOUNCE_MS > 0);
        assert!(RESCORE_POLL_INTERVAL_MS < RESCORE_DEBOUNCE_MS);
        assert!(RESCORE_MAX_WAIT_MS > RESCORE_DEBOUNCE_MS);
        // 慢速 CI/低端设备上句模型单次推理可能超过 2s；超时窗口过短会被误判为未完成而丢失重排。
        assert!(RESCORE_MAX_WAIT_MS >= 5_000, "空闲重排等待窗口需覆盖慢速设备推理");
    }
}
