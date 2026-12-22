//! 回归：短非法错拼 nihkao 在当前引擎里会被低质量纠正成「您靠」，Kotlin 纠错探测应能凭词频选出「你好」。
use std::path::{Path, PathBuf};

// 本文件内测试共用进程级句模型统计计数；串行执行避免并行测试互相污染 dropped/queued 指标。
static TEST_SERIAL: std::sync::Mutex<()> = std::sync::Mutex::new(());
fn lock_engine() -> std::sync::MutexGuard<'static, ()> {
    TEST_SERIAL.lock().unwrap_or_else(|e| e.into_inner())
}

fn setup_dict(tag: &str) -> (PathBuf, PathBuf) {
    let src = Path::new(env!("CARGO_MANIFEST_DIR")).join("../app/src/main/assets/dict");
    let work = std::env::temp_dir().join(format!("milanime-corr-{}-{}", tag, std::process::id()));
    let _ = std::fs::remove_dir_all(&work);
    let dict = work.join("dict");
    std::fs::create_dir_all(&dict).unwrap();
    for entry in std::fs::read_dir(&src).unwrap() {
        let entry = entry.unwrap();
        if !entry.file_type().unwrap().is_file() { continue; }
        if entry.file_name().to_string_lossy().ends_with(".db") || entry.file_name().to_string_lossy().ends_with(".qj") || entry.file_name().to_string_lossy().ends_with(".bin") || entry.file_name().to_string_lossy().ends_with(".safetensors") {
            std::fs::copy(entry.path(), dict.join(entry.file_name())).unwrap();
        }
    }
    (work, dict)
}

#[test]
fn probe_prefers_common_correction_for_short_typo() {
    let _guard = lock_engine();
    let (work, dict) = setup_dict("nihkao");
    assert!(milanime::engine::init(dict.to_str().unwrap()), "engine init failed");
    milanime::engine::reset();
    for ch in "nihkao".chars() { let _ = milanime::engine::push_key_snapshot(&ch.to_string()); }
    let out = milanime::engine::probe_corrections("nihao nikao");
    assert_eq!(out.first().map(String::as_str), Some("nihao"), "应选出 nihao 变体，实际={out:?}");
    assert!(out.iter().skip(1).any(|w| w == "你好"), "应返回高频纠错词「你好」，实际={out:?}");
    milanime::engine::reset();
    let snap = milanime::engine::push_key_snapshot("n");
    let _ = snap;
    milanime::engine::shutdown();
    let _ = std::fs::remove_dir_all(&work);
}

#[test]
fn neural_keyboard_and_rerank_default_on() {
    let _guard = lock_engine();
    let (work, dict) = setup_dict("rerank_default");
    assert!(milanime::engine::init(dict.to_str().unwrap()), "engine init failed");
    let (model_loaded, model_load_us) = milanime::engine::sentence_model_status();
    assert!(model_loaded, "v0.9.96 默认应真实加载 sentence-model.safetensors（load_us={model_load_us}）");
    assert!(dict.join("sentence-model.safetensors").is_file());
    milanime::engine::reset();
    let mut snap = milanime::engine::UiSnapshot::default();
    for ch in "sj".chars() { snap = milanime::engine::push_key_snapshot(&ch.to_string()); }
    assert!(!snap.candidates.is_empty(), "sj 应有候选");
    let (prefix_us, score_us, reused, computed, reranked) = milanime::engine::rerank_metrics();
    // 默认开启的神经重排必须真实参与评分（可能因保守阈值不改序）；前缀 KV 与打分都应有非零证据。
    assert!(computed > 0 && (prefix_us > 0 || score_us > 0 || reused > 0),
        "v0.9.96 默认开启神经重排后应真实评分并更新前缀 KV，实际 prefix_us={prefix_us} score_us={score_us} reused={reused} computed={computed} reranked={reranked}");
    // 可信精确/简拼首选不覆盖；换一个非可信首选（zhonggou，首选来源 dynamic）触发真实句模型评分。
    // v0.9.97：评分在后台线程异步执行，按键线程不等待；轮询等待后台真实完成，再刷新快照应用缓存分数。
    milanime::engine::reset();
    for ch in "zhonggou".chars() { let _ = milanime::engine::push_key_snapshot(&ch.to_string()); }
    let deadline = std::time::Instant::now() + std::time::Duration::from_secs(3);
    let mut calls = 0;
    let mut scored = 0;
    let mut last_us = 0;
    while std::time::Instant::now() < deadline {
        let (c, s, _, l) = milanime::engine::sentence_model_inference_metrics();
        calls = c;
        scored = s;
        last_us = l;
        if calls >= 1 && scored > 0 && last_us > 0 { break; }
        std::thread::sleep(std::time::Duration::from_millis(10));
    }
    assert!(calls >= 1 && scored > 0, "4.5 MiB 句模型应真实参与后台推理 calls={calls} scored={scored}");
    assert!(last_us > 0, "句模型推理耗时应可观测 last_us={last_us}");
    let (_, _, _, dropped, _, _, _, _) = milanime::engine::sentence_cache_metrics();
    assert_eq!(dropped, 0, "后台队列不应丢弃评分请求");
    milanime::engine::shutdown();
    let _ = std::fs::remove_dir_all(&work);
}

#[test]
fn long_sentence_rerank_applies_after_idle_poll() {
    let _guard = lock_engine();
    let (work, dict) = setup_dict("long_idle");
    assert!(milanime::engine::init(dict.to_str().unwrap()), "engine init failed");
    milanime::engine::reset();
    // 逐键路径只返回初始格点结果，不等待句模型。
    let mut snap = milanime::engine::UiSnapshot::default();
    for ch in "womenxuyaoyigegengqingxidejiejuefangan".chars() {
        snap = milanime::engine::push_key_snapshot(&ch.to_string());
    }
    assert!(!snap.candidates.is_empty(), "长句应有候选");
    // 该常用长句已纳入词库直出，初始首选可能已是目标句；仍验证空闲轮询后稳定保持该首选。
    let initial_top = snap.candidates.first().cloned().unwrap_or_default();
    let deadline = std::time::Instant::now() + std::time::Duration::from_secs(4);
    let mut top = initial_top;
    while top != "我们需要一个更清晰的解决方案" && std::time::Instant::now() < deadline {
        let s = milanime::engine::snapshot();
        if let Some(first) = s.candidates.first() { top = first.clone(); }
        if top != "我们需要一个更清晰的解决方案" {
            std::thread::sleep(std::time::Duration::from_millis(20));
        }
    }
    assert_eq!(top, "我们需要一个更清晰的解决方案", "长句首选应正确（词库直出或空闲重排修正）");
    milanime::engine::shutdown();
    let _ = std::fs::remove_dir_all(&work);
}

#[test]
fn probe_rejects_marginal_correction_that_would_override_thanks() {
    let _guard = lock_engine();
    let (work, dict) = setup_dict("xiexe");
    assert!(milanime::engine::init(dict.to_str().unwrap()), "engine init failed");
    milanime::engine::reset();
    for ch in "xiexe".chars() { let _ = milanime::engine::push_key_snapshot(&ch.to_string()); }
    // 写的 944k vs 谢谢 367k 仅 2.57 倍，不得达到 3 倍接管阈值
    let out = milanime::engine::probe_corrections("xiexie xiede");
    assert!(out.is_empty(), "边际纠错不应接管已合理的谢谢，实际={out:?}");
    milanime::engine::shutdown();
    let _ = std::fs::remove_dir_all(&work);
}

#[test]
fn four_char_dictionary_word_beats_homophone_sentence() {
    let _guard = lock_engine();
    let (work, dict) = setup_dict("four_idiom");
    assert!(milanime::engine::init(dict.to_str().unwrap()), "engine init failed");
    milanime::engine::reset();
    let mut snap = milanime::engine::UiSnapshot::default();
    for ch in "niannianyouyu".chars() {
        snap = milanime::engine::push_key_snapshot(&ch.to_string());
    }
    assert_eq!(snap.candidates.first().map(String::as_str), Some("年年有余"), "完整词库四字词应压过同音拼接句");
    // 停顿后的异步句模型也不得把词典整词首选换成同音句。
    let _ = milanime::engine::snapshot();
    std::thread::sleep(std::time::Duration::from_millis(350));
    let after = milanime::engine::snapshot();
    assert_eq!(after.candidates.first().map(String::as_str), Some("年年有余"), "空闲句模型回填后仍应保留词典整词首选");
    milanime::engine::shutdown();
    let _ = std::fs::remove_dir_all(&work);
}

#[test]
fn jianpin_dictionary_word_beats_character_by_character_sentence() {
    let _guard = lock_engine();
    let (work, dict) = setup_dict("jianpin_dict");
    assert!(milanime::engine::init(dict.to_str().unwrap()), "engine init failed");
    milanime::engine::reset();
    let mut snap = milanime::engine::UiSnapshot::default();
    for ch in "gldq".chars() {
        snap = milanime::engine::push_key_snapshot(&ch.to_string());
    }
    assert_eq!(snap.candidates.first().map(String::as_str), Some("格力电器"), "简拼完整词库词应压过逐字拼接句");
    assert_eq!(snap.candidates.get(1).map(String::as_str), Some("公路大桥"));
    milanime::engine::shutdown();
    let _ = std::fs::remove_dir_all(&work);
}

#[test]
fn jianpin_trailing_particle_is_completed_and_garbage_word_salad_filtered() {
    let _guard = lock_engine();
    let (work, dict) = setup_dict("jianpin_particle");
    assert!(milanime::engine::init(dict.to_str().unwrap()), "engine init failed");
    milanime::engine::reset();
    let mut snap = milanime::engine::UiSnapshot::default();
    for ch in "gldd".chars() {
        snap = milanime::engine::push_key_snapshot(&ch.to_string());
    }
    assert_eq!(snap.candidates.first().map(String::as_str), Some("高利贷的"), "g'l'd'd 应补全为 高利贷的");
    assert!(!snap.candidates.iter().any(|w| w == "管理的的" || w == "管理的等" || w == "过来的的"), "四字简拼虚词垃圾组合应被过滤");
    // 已有完整词典简拼整词时不得被合成候选抢占（w's'm -> 为什么）。
    milanime::engine::reset();
    let mut snap2 = milanime::engine::UiSnapshot::default();
    for ch in "wsm".chars() {
        snap2 = milanime::engine::push_key_snapshot(&ch.to_string());
    }
    assert_eq!(snap2.candidates.first().map(String::as_str), Some("为什么"));
    milanime::engine::shutdown();
    let _ = std::fs::remove_dir_all(&work);
}

fn source_layer(src: u8) -> u8 {
    match src {
        0 | 1 | 8 => 0,
        2 | 7 => 1,
        3 => 2,
        _ => 3,
    }
}

fn push_word(pre: &str) -> milanime::engine::UiSnapshot {
    milanime::engine::reset();
    let mut snap = milanime::engine::UiSnapshot::default();
    for ch in pre.chars().filter(|c| *c != '\'') {
        snap = milanime::engine::push_key_snapshot(&ch.to_string());
    }
    snap
}

#[test]
fn correction_visibility_and_hard_layers_v0119() {
    let _guard = lock_engine();
    let (work, dict) = setup_dict("layers_v0119");
    assert!(milanime::engine::init(dict.to_str().unwrap()), "engine init failed");

    // 重复尾字母多打：精确字面句仍在层 0 首位，纠错词只进纠错桶（来源 3），绝不冒充精确/前缀。
    let snap = push_word("zhongguoo");
    assert_eq!(snap.candidates.first().map(String::as_str), Some("中国哦"));
    assert_eq!(snap.sources.first().copied(), Some(milanime::engine::CAND_SOURCE_EXACT));
    let pos = snap.candidates.iter().position(|w| w == "中国").expect("中国 应出现在候选中");
    assert_eq!(snap.sources[pos], milanime::engine::CAND_SOURCE_CORRECTION, "中国 应是纠错桶");

    // 同样地：世界 / 晚上好 不因字面串恰好能切成 shi'jie'e / wan'shang'hao'o 而被当成前缀落到底层。
    let snap = push_word("shijiee");
    assert_eq!(snap.candidates.first().map(String::as_str), Some("世界额"));
    let pos = snap.candidates.iter().position(|w| w == "世界").expect("世界 应在纠错候选中");
    assert_eq!(snap.sources[pos], milanime::engine::CAND_SOURCE_CORRECTION);

    // 长句重复尾字母：层 0 最多占 36 席，仍要扫描并保留「晚上好」纠错词。
    let snap = push_word("wanshanghaoo");
    assert_eq!(snap.candidates.first().map(String::as_str), Some("晚上好哦"));
    let pos = snap.candidates.iter().position(|w| w == "晚上好").expect("晚上好 应进入 40 候选池");
    assert_eq!(snap.sources[pos], milanime::engine::CAND_SOURCE_CORRECTION);

    // 漏打字母 xiexe：谢谢 归纠错桶，不能因为供应商报了前缀 xie'x 就混进简拼层。
    let snap = push_word("xiexe");
    assert_eq!(snap.candidates.first().map(String::as_str), Some("谢谢"));
    assert_eq!(snap.sources.first().copied(), Some(milanime::engine::CAND_SOURCE_CORRECTION));

    // 邻键错打 nihkao：纠错桶内词库整词「你好」优先于生成猜句「您靠」。
    let snap = push_word("nihkao");
    assert_eq!(snap.candidates.first().map(String::as_str), Some("你好"));
    assert_eq!(snap.sources.first().copied(), Some(milanime::engine::CAND_SOURCE_CORRECTION));

    // 所有上述输入最终候选都必须满足来源层单调不降（精确→模糊→纠错→辅助）。
    for pre in ["zhongguoo", "shijiee", "wanshanghaoo", "xiexe", "nihkao"] {
        let snap = push_word(pre);
        let mut prev = 0u8;
        let mut corrections = 0usize;
        for &src in &snap.sources {
            if src == milanime::engine::CAND_SOURCE_CORRECTION {
                corrections += 1;
                // v0.9.148：CandidateSources 配额逻辑把超过 4 条的纠错溢出项稳定附到全表尾部（不丢候选）
                if corrections > 4 {
                    continue;
                }
            }
            let l = source_layer(src);
            assert!(l >= prev, "{pre} 候选来源层逆序: {src} (layer {l}) after layer {prev}; sources={:?}", snap.sources);
            prev = l;
        }
    }

    // 干净输入的精确首选保持不变。
    for (pre, expected) in [
        ("nihao", "你好"),
        ("zhongguo", "中国"),
        ("shijie", "世界"),
        ("wanshanghao", "晚上好"),
        ("xiexie", "谢谢"),
    ] {
        let snap = push_word(pre);
        assert_eq!(snap.candidates.first().map(String::as_str), Some(expected), "{pre} 干净输入首选被纠错改变");
        assert_eq!(snap.sources.first().copied(), Some(milanime::engine::CAND_SOURCE_EXACT), "{pre} 首选应为精确层");
    }
    milanime::engine::shutdown();
    let _ = std::fs::remove_dir_all(&work);
}

#[test]
fn probe_gate_skips_clean_pinyin_and_short_inputs() {
    let _guard = lock_engine();
    let (work, dict) = setup_dict("gate");
    assert!(milanime::engine::init(dict.to_str().unwrap()), "engine init failed");

    // 正常完整拼音（nihao / xiexie）不应进入纠错探测，即使调用方传了变体。
    milanime::engine::reset();
    for ch in "nihao".chars() { let _ = milanime::engine::push_key_snapshot(&ch.to_string()); }
    assert!(milanime::engine::probe_corrections("nihkao nikao").is_empty(), "正常 nihao 不应触发纠错探测");
    milanime::engine::reset();
    for ch in "xiexie".chars() { let _ = milanime::engine::push_key_snapshot(&ch.to_string()); }
    assert!(milanime::engine::probe_corrections("xiede").is_empty(), "正常 xiexie 不应触发纠错探测");

    // 3 个字母以下短串误纠率高，门控直接跳过。
    milanime::engine::reset();
    for ch in "nih".chars() { let _ = milanime::engine::push_key_snapshot(&ch.to_string()); }
    assert!(milanime::engine::probe_corrections("niho").is_empty(), "短串 nih 不应触发纠错探测");

    milanime::engine::shutdown();
    let _ = std::fs::remove_dir_all(&work);
}

#[test]
fn auto_probe_generates_variants_in_rust() {
    let _guard = lock_engine();
    let (work, dict) = setup_dict("autoprobe");
    assert!(milanime::engine::init(dict.to_str().unwrap()), "engine init failed");
    milanime::engine::reset();
    for ch in "nihkao".chars() { let _ = milanime::engine::push_key_snapshot(&ch.to_string()); }
    let out = milanime::engine::probe_auto_correction("");
    assert_eq!(out.first().map(String::as_str), Some("nihao"), "Rust 变体生成应找到 nihao，实际={out:?}");
    assert!(out.iter().skip(1).any(|w| w == "你好"), "应返回「你好」，实际={out:?}");
    // 模型提示以空格分隔串传入时仍与本地生成变体合并去重。
    let out2 = milanime::engine::probe_auto_correction("nihao");
    assert_eq!(out2.first().map(String::as_str), Some("nihao"), "模型提示参与后仍应选 nihao，实际={out2:?}");
    milanime::engine::reset();
    milanime::engine::shutdown();
    let _ = std::fs::remove_dir_all(&work);
}

#[test]
fn poll_rescoring_debounces_and_stops_when_idle() {
    let _guard = lock_engine();
    let (work, dict) = setup_dict("pollrescore");
    assert!(milanime::engine::init(dict.to_str().unwrap()), "engine init failed");
    milanime::engine::reset();
    assert_eq!(milanime::engine::poll_rescoring(), -1, "空闲时轮询应立即停止");
    let mut status = -1;
    for input in ["woyaoyigepingguohejuzi", "wobuzhidaonizaishuoshenme", "jintiantianqihenbucuowomenquwanba"] {
        milanime::engine::reset();
        for ch in input.chars() {
            let _ = milanime::engine::push_key_snapshot(&ch.to_string());
        }
        status = milanime::engine::poll_rescoring();
        if status == 0 { break; }
    }
    assert_eq!(status, 0, "长句待重排时按键后 80ms 防抖内应返回继续轮询");
    std::thread::sleep(std::time::Duration::from_millis(95));
    status = milanime::engine::poll_rescoring();
    let deadline = std::time::Instant::now() + std::time::Duration::from_secs(3);
    while status == 0 && std::time::Instant::now() < deadline {
        std::thread::sleep(std::time::Duration::from_millis(20));
        status = milanime::engine::poll_rescoring();
    }
    assert_eq!(status, 1, "防抖后后台句模型完成应返回 1 并应用候选");
    assert_eq!(milanime::engine::poll_rescoring(), -1, "应用完成后再次轮询应停止");
    milanime::engine::reset();
    milanime::engine::shutdown();
    let _ = std::fs::remove_dir_all(&work);
}
