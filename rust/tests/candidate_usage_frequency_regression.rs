//! v0.9.101 回归：
//! 1) 每键最多 40 个候选（单字母展开 / 普通候选 / 展示快照 / 选词下标映射一致）；
//! 2) 真正的累计频率排序：按 (编码/上下文, 候选词) 持久记录选择次数；同一编码/上下文累计选过
//!    2 次及以上后进入用户优先档（次数越多越前，优先于任意静态词频），只选 1 次仍只给有界对数增益；
//!    A 选 3 次 > B 选 1 次（即使 B 后选），跨会话/重启保持；
//! 3) 单字、词组、单字母展开、模糊音、简拼均生效；重置学习数据清空计数；未使用词不被误伤。
use std::path::{Path, PathBuf};

use milanime::engine::UiSnapshot;

/// 复制真实词典（不含 4.5MiB 句模型，避免后台异步句模型回填带来的排序时序抖动；
/// 神经重排 msime-rerank.bin 仍保留，验证累计频率排序叠加在原有重排之后）。
fn setup_dict(tag: &str) -> (PathBuf, PathBuf) {
    let src = Path::new(env!("CARGO_MANIFEST_DIR")).join("../app/src/main/assets/dict");
    let work = std::env::temp_dir().join(format!(
        "milanime-usage-{}-{}",
        tag,
        std::process::id()
    ));
    let _ = std::fs::remove_dir_all(&work);
    let dict = work.join("dict");
    std::fs::create_dir_all(&dict).unwrap();
    for entry in std::fs::read_dir(&src).unwrap() {
        let entry = entry.unwrap();
        if !entry.file_type().unwrap().is_file() {
            continue;
        }
        let name = entry.file_name().to_string_lossy().to_string();
        if name.ends_with(".safetensors") {
            continue;
        }
        if name.ends_with(".db") || name.ends_with(".qj") || name.ends_with(".bin") {
            std::fs::copy(entry.path(), dict.join(&name)).unwrap();
        }
    }
    (work, dict)
}

fn candidates_for(input: &str) -> UiSnapshot {
    milanime::engine::reset();
    let mut snap = UiSnapshot::default();
    for ch in input.chars() {
        snap = milanime::engine::push_key_snapshot(&ch.to_string());
    }
    assert!(!snap.prediction, "{input} 应为组字态");
    assert!(snap.candidates.len() <= 40, "{input} 候选不得超过 40: {}", snap.candidates.len());
    snap
}

/// 按当前展示快照中的下标选中指定词，返回实际上屏文本；用于验证选词映射未因学习重排错位。
fn pick_word(input: &str, word: &str) -> String {
    let snap = candidates_for(input);
    let idx = snap
        .candidates
        .iter()
        .position(|w| w == word)
        .unwrap_or_else(|| panic!("输入 {input} 候选未包含「{word}」: {:?}", snap.candidates));
    let (text, _) = milanime::engine::select_snapshot(idx);
    milanime::engine::reset();
    text
}

fn is_han(w: &str) -> bool {
    !w.is_empty() && w.chars().all(|c| ('\u{4e00}'..='\u{9fff}').contains(&c))
}

fn first_unused_candidate<'a>(snap: &'a UiSnapshot, used: &[&str], min_chars: usize) -> &'a str {
    snap.candidates
        .iter()
        .find(|w| is_han(w) && w.chars().count() >= min_chars && !used.contains(&w.as_str()))
        .map(String::as_str)
        .unwrap_or_else(|| panic!("找不到可用候选: {:?}", snap.candidates))
}

#[test]
fn cumulative_usage_orders_a3_before_b1_across_restart_and_reset_clears_counts() {
    let (work, dict) = setup_dict("ni");
    let dict_dir = dict.to_str().unwrap();
    assert!(milanime::engine::init(dict_dir), "engine init failed");

    let base = candidates_for("ni");
    assert_eq!(base.candidates.len(), 40, "普通整句/词组候选应按 40 上限展示");
    let top = base.candidates[0].clone();
    let a = base.candidates[3].clone(); // 拟（1346）与相邻尼/逆/泥同量级
    let b = base.candidates[5].clone(); // 腻（946），权重低于 A
    assert_ne!(a, b);
    assert!(is_han(&a) && is_han(&b), "回归词应选单字: {a} {b}");

    // A 选 3 次、B 最后才选 1 次：A 已进入用户优先档，应排在首位（即使「你」静态词频高两个数量级）；
    // B 仅选 1 次只得到有界对数增益，不得越过累计 3 次的 A。
    for _ in 0..3 {
        assert_eq!(pick_word("ni", &a), a, "展示下标选词必须上屏同一词");
    }
    let after_a = candidates_for("ni");
    assert_eq!(after_a.candidates[0], a, "累计选 3 次的个人用字应排首位: {:?}", after_a.candidates);
    assert_eq!(after_a.candidates[1], top, "原高频首位退居第 2: {:?}", after_a.candidates);
    assert!(after_a.candidates.len() <= 40);

    assert_eq!(pick_word("ni", &b), b, "展示下标选词必须上屏同一词");
    let learned = candidates_for("ni");
    assert_eq!(learned.candidates.len(), 40);
    assert_eq!(learned.candidates[0], a, "A(3次) 应保持首位");
    let pos_a = learned.candidates.iter().position(|w| *w == a).unwrap();
    let pos_b = learned.candidates.iter().position(|w| *w == b).unwrap();
    assert!(pos_a < pos_b, "A(3次) 应压过更近但只选 1 次的 B: a={pos_a} b={pos_b}");

    // 未使用词不被误伤：过滤 A/B 后，其余候选保持原静态/神经顺序。
    let rest_before: Vec<&String> = base.candidates.iter().filter(|w| **w != a && **w != b).collect();
    let rest_after: Vec<&String> = learned.candidates.iter().filter(|w| **w != a && **w != b).collect();
    assert_eq!(rest_after, rest_before, "未使用候选的相对顺序不得改变");

    // 换会话/重启后仍保持累计排序。
    milanime::engine::shutdown();
    assert!(milanime::engine::init(dict_dir), "engine re-init failed");
    let restarted = candidates_for("ni");
    assert_eq!(restarted.candidates, learned.candidates, "重启后累计频率排序必须保持");

    // 用户配置页“重置学习数据”应清空计数，回到原始静态顺序。
    assert!(milanime::engine::reset_learning(), "reset_learning failed");
    let cleared = candidates_for("ni");
    assert_eq!(cleared.candidates, base.candidates, "重置学习数据后累计次数与排序应清空");

    milanime::engine::shutdown();
    let _ = std::fs::remove_dir_all(work);
}

#[test]
fn single_letter_expansion_uses_forty_cap_and_learned_char_rises_to_front() {
    let (work, dict) = setup_dict("single");
    let dict_dir = dict.to_str().unwrap();
    assert!(milanime::engine::init(dict_dir), "engine init failed");

    let base = candidates_for("n");
    assert_eq!(base.candidates.len(), 40, "单字母展开必须收敛为 40 个候选");
    // 选与首位「年」权重接近的「你」，选 2 次后可凭有界对数增益合法上浮到第 1。
    let a = base.candidates[1].clone();
    assert!(a.chars().count() == 1);

    for _ in 0..2 {
        assert_eq!(pick_word("n", &a), a);
    }
    // 单字母再次按键仍走展开路径（expand_single_letter_from_buf），快照须保持 40 上限并应用累计排序。
    let learned = candidates_for("n");
    assert_eq!(learned.candidates.len(), 40);
    assert_eq!(learned.candidates[0], a, "单字母展开快照里相邻权重词选 2 次后应排第 1");

    // 重复读取当前快照（不按键）保持同一累计排序，不被重新展开打回原顺序。
    let same = milanime::engine::snapshot();
    assert_eq!(same.candidates, learned.candidates);

    milanime::engine::shutdown();
    assert!(milanime::engine::init(dict_dir), "engine re-init failed");
    let restarted = candidates_for("n");
    assert_eq!(restarted.candidates.len(), 40);
    assert_eq!(restarted.candidates[0], a, "重启后单字母展开累计排序保持");

    milanime::engine::shutdown();
    let _ = std::fs::remove_dir_all(work);
}

#[test]
fn phrase_fuzzy_and_jianpin_usage_ranking_persist_and_reset_clears_all() {
    let (work, dict) = setup_dict("contexts");
    let dict_dir = dict.to_str().unwrap();
    assert!(milanime::engine::init(dict_dir), "engine init failed");

    // 1) 完整全拼 nihao：低频「拟好」选 1 次仅给有界增益，不得压过常用「你好」；
    // 同一编码累计选满 2 次后进入用户优先档，稳定排首位。
    let base_nihao = candidates_for("nihao");
    assert_eq!(base_nihao.candidates[0], "你好");
    let low_phrase = "拟好".to_owned();
    assert_eq!(pick_word("nihao", &low_phrase), low_phrase);
    assert_eq!(candidates_for("nihao").candidates[0], "你好", "只选 1 次不得压过常用词");
    assert_eq!(pick_word("nihao", &low_phrase), low_phrase);
    let learned_nihao = candidates_for("nihao");
    assert_eq!(learned_nihao.candidates[0], low_phrase, "累计选 2 次应排首选: {:?}", learned_nihao.candidates);

    // 1b) 同量级词组 shide：是的(76441) > 使得(28413) > 时的(18395)。
    // 时的 选 1 次只能越过 使得、不能越过 是的；累计选满 2 次后进入用户优先档排首位。
    let base_shide = candidates_for("shide");
    assert_eq!(base_shide.candidates[0], "是的");
    assert_eq!(base_shide.candidates[1], "使得");
    assert_eq!(base_shide.candidates[2], "时的");
    assert_eq!(pick_word("shide", "时的"), "时的");
    let one_shide = candidates_for("shide");
    assert_eq!(one_shide.candidates[0], "是的", "选 1 次不得越过 4 倍权重的 是的");
    assert_eq!(one_shide.candidates[1], "时的", "选 1 次应越过 使得");
    assert_eq!(pick_word("shide", "时的"), "时的");
    let learned_shide = candidates_for("shide");
    assert_eq!(learned_shide.candidates[0], "时的", "累计选 2 次后排首位");

    // 2) 模糊音（z/zh 模糊串 zongguo）：低频「种过」选 1 次仍不得压过高频「中国」；
    // 累计选满 2 次后作为个人常用词排首位。
    let base_fuzzy = candidates_for("zongguo");
    assert!(base_fuzzy.candidates.len() >= 2, "模糊音串应有至少 2 个候选: {:?}", base_fuzzy.candidates);
    assert_eq!(base_fuzzy.candidates[0], "中国", "zongguo 首选应为模糊整词中国");
    assert_eq!(base_fuzzy.sources[0], milanime::engine::CAND_SOURCE_FUZZY);
    assert_eq!(pick_word("zongguo", "种过"), "种过");
    assert_eq!(candidates_for("zongguo").candidates[0], "中国", "模糊候选只选 1 次不得覆盖高频中国");
    assert_eq!(pick_word("zongguo", "种过"), "种过");
    let learned_fuzzy = candidates_for("zongguo");
    assert_eq!(learned_fuzzy.candidates[0], "种过", "累计选 2 次后模糊个人用词应排首选");

    // 3) 声母简拼（zg）：持续选择「中国」后应能稳定排在「这个」前，且次数越多越稳。
    let base_jianpin = candidates_for("zg");
    assert!(base_jianpin.candidates.len() >= 2, "简拼 zg 应有至少 2 个候选: {:?}", base_jianpin.candidates);
    assert_eq!(base_jianpin.candidates[0], "这个");
    assert_eq!(base_jianpin.candidates[1], "中国");
    for _ in 0..6 {
        assert_eq!(pick_word("zg", "中国"), "中国");
    }
    let learned_jianpin = candidates_for("zg");
    assert_eq!(learned_jianpin.candidates[0], "中国", "简拼路径持续选择后应能上浮到首位");

    // 重启后学习排序均保持
    milanime::engine::shutdown();
    assert!(milanime::engine::init(dict_dir), "engine re-init failed");
    assert_eq!(candidates_for("shide").candidates[0], "时的", "重启后词组累计排序保持");
    assert_eq!(candidates_for("nihao").candidates[0], "拟好", "重启后个人常用词排序保持");
    assert_eq!(candidates_for("zg").candidates[0], "中国", "重启后简拼累计排序保持");

    // 重置学习数据清空全部累计计数，恢复原始顺序
    assert!(milanime::engine::reset_learning(), "reset_learning failed");
    assert_eq!(candidates_for("nihao").candidates, base_nihao.candidates, "重置后 nihao 应恢复原始顺序");
    assert_eq!(candidates_for("shide").candidates, base_shide.candidates, "重置后 shide 应恢复原始顺序");
    assert_eq!(candidates_for("zongguo").candidates, base_fuzzy.candidates, "重置后 zongguo 应恢复原始顺序");
    assert_eq!(candidates_for("zg").candidates, base_jianpin.candidates, "重置后 zg 应恢复原始顺序");

    milanime::engine::shutdown();
    let _ = std::fs::remove_dir_all(work);
}

#[test]
fn private_mode_keeps_learned_ranking_and_composition_but_mutes_new_writes() {
    let (work, dict) = setup_dict("privacy");
    let dict_dir = dict.to_str().unwrap();
    assert!(milanime::engine::init(dict_dir), "engine init failed");

    let base = candidates_for("ni");
    let top = base.candidates[0].clone();
    let a = base.candidates[3].clone();
    let b = base.candidates[5].clone();
    assert!(is_han(&a) && is_han(&b));

    // 公开输入里学习 A 两次，建立用户优先排序基线（A 排首位，原高频首位第 2）。
    for _ in 0..2 {
        assert_eq!(pick_word("ni", &a), a);
    }
    let learned = candidates_for("ni");
    assert_eq!(learned.candidates[0], a, "累计选 2 次后 A 应排首位");
    assert_eq!(learned.candidates[1], top, "原高频首位退居第 2");

    // 进入私有输入：只静音写入，不重建会话、不清当前组字，候选顺序保持学习后的结果。
    milanime::engine::reset();
    let mut composing = UiSnapshot::default();
    for ch in "ni".chars() {
        composing = milanime::engine::push_key_snapshot(&ch.to_string());
    }
    let before_private = composing.clone();
    assert!(milanime::engine::set_learning_enabled(false));
    let in_private = milanime::engine::snapshot();
    assert_eq!(in_private.preedit, before_private.preedit, "静音写入不得清空当前组字");
    assert_eq!(in_private.candidates, before_private.candidates, "静音写入不得改变候选排序");
    assert_eq!(in_private.candidates[0], a, "私有输入仍应读到已学排序");

    // 私有输入中连续选 B 三次：排序保持学习后的结果，B 的选择次数不得写入学习库。
    for _ in 0..3 {
        assert_eq!(pick_word("ni", &b), b);
    }
    let still_private = candidates_for("ni");
    assert_eq!(still_private.candidates, learned.candidates, "私有输入选择不得改变候选排序");
    assert_eq!(milanime::engine::learned_usage_count("ni", &b), 0, "私有输入不得记录学习次数");

    // 恢复公开并重启：确认私有输入期间的选择没有持久化。
    assert!(milanime::engine::set_learning_enabled(true));
    milanime::engine::shutdown();
    assert!(milanime::engine::init(dict_dir), "engine re-init failed");
    let restarted = candidates_for("ni");
    assert_eq!(restarted.candidates, learned.candidates, "私有输入期间的选词不得写入持久化学习");
    assert_eq!(milanime::engine::learned_usage_count("ni", &b), 0);

    // 公开输入里选择 B 一次，确认写入开关恢复；B 只选 1 次不得越过已累计 2 次的 A。
    assert_eq!(pick_word("ni", &b), b);
    let after_public = candidates_for("ni");
    assert_eq!(after_public.candidates[0], a, "恢复公开后累计 2 次的 A 仍排首位");
    assert_eq!(milanime::engine::learned_usage_count("ni", &b), 1, "恢复公开后学习次数正常写入");

    milanime::engine::shutdown();
    let _ = std::fs::remove_dir_all(work);
}

#[test]
fn repeated_word_beats_one_off_typed_history_promotion() {
    let (work, dict) = setup_dict("history_priority");
    let dict_dir = dict.to_str().unwrap();
    assert!(milanime::engine::init(dict_dir), "engine init failed");
    milanime::engine::set_typed_history(Vec::new());
    milanime::engine::set_typed_history_allowed(true);

    let base = candidates_for("ni");
    let top = base.candidates[0].clone();
    let a = base.candidates[3].clone();
    assert_ne!(a, top);
    for _ in 0..2 {
        assert_eq!(pick_word("ni", &a), a);
    }
    assert_eq!(candidates_for("ni").candidates[0], a, "累计 2 次后 A 应排首位");

    // 宿主同步的“上次上屏词”是原高频首位「你」，只选过 1 次；其记忆提升不得把累计 2 次的 A 顶下去。
    milanime::engine::set_typed_history(vec![format!("ni\u{1}{top}")]);
    let snap = candidates_for("ni");
    assert_eq!(snap.candidates[0], a, "经常打的字应继续压过一次性的最近上屏记忆: {:?}", snap.candidates);
    assert_eq!(snap.candidates[1], top, "最近上屏词保持第 2: {:?}", snap.candidates);

    milanime::engine::set_typed_history(Vec::new());
    milanime::engine::shutdown();
    let _ = std::fs::remove_dir_all(work);
}

#[test]
fn hidden_words_sync_filters_rust_snapshot_and_restores_order() {
    let (work, dict) = setup_dict("hidden");
    let dict_dir = dict.to_str().unwrap();
    assert!(milanime::engine::init(dict_dir), "engine init failed");

    let base = candidates_for("ni");
    assert!(base.candidates.len() >= 3);
    let victim = base.candidates[0].clone();

    // 隐藏词集合同步到 Rust 候选策略层后，当前快照重新生成并剔除该词，其余顺序不变。
    milanime::engine::set_hidden_words(vec![victim.clone()]);
    let filtered = candidates_for("ni");
    assert!(!filtered.candidates.contains(&victim), "隐藏词不得出现在 Rust 快照");
    assert_eq!(filtered.candidates, base.candidates[1..].to_vec(), "隐藏后其余候选顺序应保持不变");

    // 清空隐藏词集合并重新取快照，原候选与顺序恢复。
    milanime::engine::set_hidden_words(Vec::new());
    let restored = candidates_for("ni");
    assert_eq!(restored.candidates, base.candidates, "清空隐藏词后应恢复完整候选顺序");

    milanime::engine::shutdown();
    let _ = std::fs::remove_dir_all(work);
}
