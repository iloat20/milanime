//! 回归：短非法错拼 nihkao 在当前引擎里会被低质量纠正成「您靠」，Kotlin 纠错探测应能凭词频选出「你好」。
use std::path::{Path, PathBuf};

fn setup_dict(tag: &str) -> (PathBuf, PathBuf) {
    let src = Path::new(env!("CARGO_MANIFEST_DIR")).join("../app/src/main/assets/dict");
    let work = std::env::temp_dir().join(format!("milaniem-corr-{}-{}", tag, std::process::id()));
    let _ = std::fs::remove_dir_all(&work);
    let dict = work.join("dict");
    std::fs::create_dir_all(&dict).unwrap();
    for entry in std::fs::read_dir(&src).unwrap() {
        let entry = entry.unwrap();
        if !entry.file_type().unwrap().is_file() { continue; }
        if entry.file_name().to_string_lossy().ends_with(".db") || entry.file_name().to_string_lossy().ends_with(".idx") || entry.file_name().to_string_lossy().ends_with(".bin") || entry.file_name().to_string_lossy().ends_with(".safetensors") {
            std::fs::copy(entry.path(), dict.join(entry.file_name())).unwrap();
        }
    }
    (work, dict)
}

#[test]
fn probe_prefers_common_correction_for_short_typo() {
    let (work, dict) = setup_dict("nihkao");
    assert!(milaniem::engine::init(dict.to_str().unwrap()), "engine init failed");
    milaniem::engine::reset();
    for ch in "nihkao".chars() { let _ = milaniem::engine::push_key_snapshot(&ch.to_string()); }
    let out = milaniem::engine::probe_corrections("nihao nikao");
    assert_eq!(out.first().map(String::as_str), Some("nihao"), "应选出 nihao 变体，实际={out:?}");
    assert!(out.iter().skip(1).any(|w| w == "你好"), "应返回高频纠错词「你好」，实际={out:?}");
    milaniem::engine::reset();
    let snap = milaniem::engine::push_key_snapshot("n");
    let _ = snap;
    milaniem::engine::shutdown();
    let _ = std::fs::remove_dir_all(&work);
}

#[test]
fn neural_keyboard_and_rerank_default_on() {
    let (work, dict) = setup_dict("rerank_default");
    assert!(milaniem::engine::init(dict.to_str().unwrap()), "engine init failed");
    let (model_loaded, model_load_us) = milaniem::engine::sentence_model_status();
    assert!(model_loaded, "v0.9.96 默认应真实加载 sentence-model.safetensors（load_us={model_load_us}）");
    assert!(dict.join("sentence-model.safetensors").is_file());
    milaniem::engine::reset();
    let mut snap = milaniem::engine::UiSnapshot::default();
    for ch in "sj".chars() { snap = milaniem::engine::push_key_snapshot(&ch.to_string()); }
    assert!(!snap.candidates.is_empty(), "sj 应有候选");
    let (prefix_us, score_us, reused, computed, reranked) = milaniem::engine::rerank_metrics();
    // 默认开启的神经重排必须真实参与评分（可能因保守阈值不改序）；前缀 KV 与打分都应有非零证据。
    assert!(computed > 0 && (prefix_us > 0 || score_us > 0 || reused > 0),
        "v0.9.96 默认开启神经重排后应真实评分并更新前缀 KV，实际 prefix_us={prefix_us} score_us={score_us} reused={reused} computed={computed} reranked={reranked}");
    // 可信精确/简拼首选不覆盖；换一个非可信首选（zhonggou，首选来源 dynamic）触发真实句模型评分。
    // v0.9.97：评分在后台线程异步执行，按键线程不等待；轮询等待后台真实完成，再刷新快照应用缓存分数。
    milaniem::engine::reset();
    for ch in "zhonggou".chars() { let _ = milaniem::engine::push_key_snapshot(&ch.to_string()); }
    let deadline = std::time::Instant::now() + std::time::Duration::from_secs(3);
    let mut calls = 0;
    let mut scored = 0;
    let mut last_us = 0;
    while std::time::Instant::now() < deadline {
        let (c, s, _, l) = milaniem::engine::sentence_model_inference_metrics();
        calls = c;
        scored = s;
        last_us = l;
        if calls >= 3 && scored > 0 && last_us > 0 { break; }
        std::thread::sleep(std::time::Duration::from_millis(10));
    }
    assert!(calls >= 3 && scored > 0, "4.5 MiB 句模型应真实参与后台推理 calls={calls} scored={scored}");
    assert!(last_us > 0, "句模型推理耗时应可观测 last_us={last_us}");
    // 再次输入同一串：命中后台结果并应用（zhonggou 应出现模型提升），证明异步补充稳定生效。
    milaniem::engine::reset();
    for ch in "zhonggou".chars() { let _ = milaniem::engine::push_key_snapshot(&ch.to_string()); }
    let (hits, misses, _, dropped, _, _, promotions, _) = milaniem::engine::sentence_cache_metrics();
    assert!(hits > 0, "后台评分完成后同一状态快照应命中缓存 hits={hits} misses={misses}");
    assert_eq!(dropped, 0, "后台队列不应丢弃评分请求");
    assert!(promotions > 0, "缓存分数应用后应产生真实提升 promotions={promotions}");
    milaniem::engine::shutdown();
    let _ = std::fs::remove_dir_all(&work);
}

#[test]
fn probe_rejects_marginal_correction_that_would_override_thanks() {
    let (work, dict) = setup_dict("xiexe");
    assert!(milaniem::engine::init(dict.to_str().unwrap()), "engine init failed");
    milaniem::engine::reset();
    for ch in "xiexe".chars() { let _ = milaniem::engine::push_key_snapshot(&ch.to_string()); }
    // 写的 944k vs 谢谢 367k 仅 2.57 倍，不得达到 3 倍接管阈值
    let out = milaniem::engine::probe_corrections("xiexie xiede");
    assert!(out.is_empty(), "边际纠错不应接管已合理的谢谢，实际={out:?}");
    milaniem::engine::shutdown();
    let _ = std::fs::remove_dir_all(&work);
}
