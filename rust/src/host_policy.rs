//! 宿主兼容策略适配层：集中 milanime 在水杉引擎（`msime-engine`）之上仍保留的补偿判定。
//!
//! 迁移到水杉主仓后，原先散落在 `engine.rs` 多个分支里的“引擎一套、宿主再补一套”策略
//! 逐步收敛到这里。每一项都标注上游对应行为与保留理由，便于后续同步上游时直接核对：
//!
//! | 宿主策略 | 上游对应行为 | 状态 |
//! | --- | --- | --- |
//! | 长整句精确优先（≥5 字） | `quanpin::fuzzy_completion_order` 的 `yield_stand_in_sentence_to_fuzzy_rows` / `lead_whole_fuzzy_before_completion` | 上游只保证覆盖全部输入的模糊整词行；整句级“精确读法优先于模糊读法”仍由宿主兜底，待上游整句排序覆盖后删除 |
//! | 重复尾字母笔误降级 | `pinyin::typos`（一处编辑纠错）与 `CandidateSource::Corrected` | 上游会把字面句标为 sentence association 而非纠错；宿主仍需把含重复尾字母的字面句降出主精确层，保留差分测试 |
//! | 混输/模糊整词权重门控 | 上游原始行顺序 + `CandidatePolicy` 权重阈值（`log1p_milli_v1`） | 上游已保证同权整词行不被补全压住；跨层（补全/简拼 vs 模糊）比较由宿主按权重执行，保留差分测试 |
//! | 纠错探针稳定排序 | `Session::display_snapshot` 的候选顺序 | 探针只做非模糊轻微前置，必须稳定、不改其余引擎顺序；上游探针排序覆盖前保留 |
//!
//! 注意：这里只放纯决策函数，不碰候选数组存储、不做 I/O，方便用单元测试锁定与上游
//! 行为的差分边界；策略阈值统一在 `engine_policy.rs` 维护。

/// 长整句精确优先：完整多音节且精确/补全/纠错候选原本排在模糊候选之后时，
/// 若两条都是 ≥5 字的整句，仍让精确读法先于模糊读法（zhen'hao → 真好 优于 zheng'hao → 正好）。
/// 4 字完整词（如模糊展开的神火股份）不参与该后置，避免误伤真实词库词。
pub(crate) fn should_defer_fuzzy_when_exact(
    first_strong: Option<usize>,
    first_fuzzy: Option<usize>,
    is_long: impl Fn(usize) -> bool,
) -> bool {
    match (first_strong, first_fuzzy) {
        (Some(s), Some(f)) if f < s => is_long(s) && is_long(f),
        _ => false,
    }
}

/// 输入是否为“完整音节末尾多打一个相同字母”的笔误（如 zhong'guo'o、shi'jie'e）。
/// 必须要求最后一段只有单个字母且与前一个字母相同，避免把合法双拼词（如 ha'ha → 哈哈）误判成笔误。
pub(crate) fn has_doubled_tail_letter(preedit: &str) -> bool {
    let Some(last_segment) = preedit.rsplit('\'').next() else {
        return false;
    };
    if last_segment.len() != 1 {
        return false;
    }
    let raw: Vec<u8> = preedit
        .bytes()
        .filter(|b| b.is_ascii_lowercase())
        .collect();
    raw.len() >= 2 && raw[raw.len() - 1] == raw[raw.len() - 2]
}

/// 读法 `read` 是否等于原串删掉一个“与相邻字母重复”的多打字母（如 zhongguoo → zhongguo）。
/// 这类候选是多打纠错，只能进纠错桶，不能因为原串恰好还能切成 zhong'guo'o 就伪装成精确/前缀。
pub(crate) fn is_repeated_extra_letter(raw: &str, read: &str) -> bool {
    let rb = raw.as_bytes();
    let cb = read.as_bytes();
    if rb.len() != cb.len() + 1 {
        return false;
    }
    let mut i = 0usize;
    while i < cb.len() && rb[i] == cb[i] {
        i += 1;
    }
    if i == cb.len() {
        return !cb.is_empty() && rb[cb.len()] == cb[cb.len() - 1];
    }
    let duplicated = (i > 0 && rb[i] == rb[i - 1]) || (i + 1 < rb.len() && rb[i] == rb[i + 1]);
    duplicated && rb[i + 1..] == cb[i..]
}

/// 混输里的模糊整词是否允许留在主层竞争：
/// - 必须是覆盖全部输入的真实词库整词（非 Generated 整句）；
/// - 强候选（精确/补全/纠错真实词）权重不高于它；
/// - 且当前没有简拼整词领先（简拼整词优先，如 buff → 不丰富）。
pub(crate) fn fuzzy_whole_word_can_lead(
    top_fuzzy_whole_word: bool,
    top_strong_weight: i64,
    top_fuzzy_weight: i64,
    has_jianpin_leader: bool,
) -> bool {
    top_fuzzy_whole_word && top_strong_weight <= top_fuzzy_weight && !has_jianpin_leader
}

/// 权重感知的模糊后置判定：
/// 强候选权重更高，或输入尚未完整（非纯简拼）时，把模糊候选后置到补全/纠错之后；
/// 高权模糊整词（zongguo → 中国、sen'huo'g'f → 神火股份）保留主层竞争位置。
pub(crate) fn should_defer_fuzzy_weighted(
    pure_initial: bool,
    complete: bool,
    top_fuzzy_weight: i64,
    top_strong_weight: i64,
    fuzzy_whole_word_can_lead: bool,
) -> bool {
    top_fuzzy_weight != i64::MIN
        && !pure_initial
        && !fuzzy_whole_word_can_lead
        && (top_strong_weight > top_fuzzy_weight || !complete)
}

/// 纠错探针候选的稳定排序：只把非模糊候选轻微前置，同组内严格保持引擎原有顺序。
/// `slice::sort_by_key` 是稳定排序，因此不会打乱上游 `display_snapshot` 的同权重顺序。
pub(crate) fn sort_probe_nonfuzzy_first<T>(items: &mut [T], is_fuzzy: impl Fn(&T) -> bool) {
    items.sort_by_key(|item| u8::from(is_fuzzy(item)));
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn long_exact_sentence_only_defers_when_both_are_long() {
        let long = |i: usize| i < 2;
        // 模糊排前面、精确排后面且两条都是长句 → 后置模糊
        assert!(should_defer_fuzzy_when_exact(Some(1), Some(0), long));
        // 4 字词不触发长整句优先
        assert!(!should_defer_fuzzy_when_exact(Some(1), Some(0), |i| i == 0));
        // 精确本来就排前面 → 不需要后置
        assert!(!should_defer_fuzzy_when_exact(Some(0), Some(1), long));
        // 缺少任一侧 → 不动作
        assert!(!should_defer_fuzzy_when_exact(None, Some(0), long));
    }

    #[test]
    fn repetitive_extra_letter_detection() {
        assert!(has_doubled_tail_letter("zhong'guo'o"));
        assert!(has_doubled_tail_letter("wan'shang'hao'o"));
        assert!(!has_doubled_tail_letter("ha'ha"));
        assert!(!has_doubled_tail_letter("zhong'guo"));

        assert!(is_repeated_extra_letter("zhongguoo", "zhongguo"));
        assert!(is_repeated_extra_letter("zhonngguo", "zhongguo"));
        assert!(is_repeated_extra_letter("zhongguuo", "zhongguo"));
        assert!(!is_repeated_extra_letter("zhongguo", "zhongguo"));
        assert!(!is_repeated_extra_letter("zhongguo", "zhongg"));
    }

    #[test]
    fn fuzzy_whole_word_weight_gate() {
        // 高权模糊整词且无强候选/简拼压过它 → 可主层竞争
        assert!(fuzzy_whole_word_can_lead(true, 100, 200, false));
        assert!(fuzzy_whole_word_can_lead(true, 200, 200, false));
        // 强候选更重、非整词、或简拼领先 → 不得主层
        assert!(!fuzzy_whole_word_can_lead(true, 201, 200, false));
        assert!(!fuzzy_whole_word_can_lead(false, 100, 200, false));
        assert!(!fuzzy_whole_word_can_lead(true, 100, 200, true));

        assert!(!should_defer_fuzzy_weighted(
            true, true, 200, 100, false
        ));
        assert!(should_defer_fuzzy_weighted(
            false, true, 200, 201, false
        ));
        assert!(should_defer_fuzzy_weighted(
            false, false, 200, 100, false
        ));
        assert!(!should_defer_fuzzy_weighted(
            false, false, 200, 100, true
        ));
        assert!(!should_defer_fuzzy_weighted(
            false, true, i64::MIN, 100, false
        ));
    }

    #[test]
    fn probe_sort_is_stable_within_groups() {
        let mut items = [("a", true), ("b", false), ("c", true), ("d", false), ("e", false)];
        sort_probe_nonfuzzy_first(&mut items, |item| item.1);
        assert_eq!(
            items,
            [("b", false), ("d", false), ("e", false), ("a", true), ("c", true)]
        );
    }
}