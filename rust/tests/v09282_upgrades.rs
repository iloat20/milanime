//! v0.9.282 升级回归：纠错双桶门控、神经下一词联想与异步联想快照失效。
use std::path::{Path, PathBuf};

use milanime::correction::{fault_tolerant_gate, tolerant_bucket_lead_margin};

fn setup_engine_dict(tag: &str) -> PathBuf {
    let src = Path::new(env!("CARGO_MANIFEST_DIR")).join("../app/src/main/assets/dict");
    let work = std::env::temp_dir().join(format!("milanime-v09282-{}-{}", tag, std::process::id()));
    let _ = std::fs::remove_dir_all(&work);
    let dict = work.join("dict");
    std::fs::create_dir_all(&dict).unwrap();
    for entry in std::fs::read_dir(&src).unwrap() {
        let entry = entry.unwrap();
        if !entry.file_type().unwrap().is_file() { continue; }
        let name = entry.file_name().to_string_lossy().to_string();
        if name.ends_with(".db") || name.ends_with(".qj") || name.ends_with(".bin")
            || name.ends_with(".safetensors") || name.ends_with(".tsv")
            || name == "dict_manifest.json"
        {
            std::fs::copy(entry.path(), dict.join(&name)).unwrap();
        }
    }
    dict
}

#[test]
fn correction_dual_bucket_gate_protects_exact_and_short_inputs() {
    // 精确桶永远放行。
    assert!(fault_tolerant_gate(4, 0, false, true, false, 5000, 100));
    // 4 字母两处编辑：没有压倒性收益时拒绝；niko 型高收益 + 2000 以上放行。
    assert!(!fault_tolerant_gate(4, 1700, true, true, false, 3401, 5000));
    // niko 型两处编辑且收益明显超过原精确词库候选 2000 分以上时放行。
    assert!(fault_tolerant_gate(4, 1700, true, true, false, 3401, 6204));
    assert!(fault_tolerant_gate(4, 1700, true, false, false, 0, 1));
    // 强精确词典命中必须被容错桶领先至少 150 分才可翻盘。
    assert!(!fault_tolerant_gate(6, 400, true, true, false, 5000, 5150));
    assert!(fault_tolerant_gate(6, 400, true, true, false, 5000, 5151));
    // 重复尾字母折叠路径保持既有放行语义。
    assert!(fault_tolerant_gate(8, 600, false, true, true, 5000, 100));
    assert_eq!(tolerant_bucket_lead_margin(true), 250);
    assert_eq!(tolerant_bucket_lead_margin(false), 500);
}

#[test]
fn async_prediction_snapshot_invalidates_and_neural_rerank_is_stable() {
    let dict = setup_engine_dict("prediction");
    assert!(milanime::engine::init(dict.to_str().unwrap()), "engine init failed");
    milanime::engine::reset();
    milanime::engine::set_rescoring_context("今天会议");
    for ch in "huiyi".chars() {
        milanime::engine::push_key_snapshot(&ch.to_string());
    }
    let first = milanime::engine::snapshot();
    assert!(!first.candidates.is_empty());
    let (text, _) = milanime::engine::select_snapshot(0);
    assert!(!text.is_empty());
    milanime::engine::set_rescoring_context(&format!("今天会议{text}"));

    // 异步联想就绪后，poll_prediction 必须让旧快照失效并在后续 snapshot() 中回填。
    let mut prediction = None;
    for _ in 0..80 {
        let snap = milanime::engine::snapshot();
        if snap.prediction && !snap.candidates.is_empty() {
            prediction = Some(snap);
            break;
        }
        std::thread::sleep(std::time::Duration::from_millis(10));
    }
    let first_pred = prediction.expect("联想未在 800ms 内就绪");
    assert!(first_pred.candidates.len() >= 8, "联想过少: {:?}", first_pred.candidates);
    assert!(first_pred.candidates.iter().all(|w| w.chars().all(|c| ('\u{4E00}'..='\u{9FFF}').contains(&c))));
    // 神经联想重排只执行一次，重复刷新顺序稳定（不闪烁、不丢候选）。
    let again = milanime::engine::snapshot();
    assert_eq!(first_pred.candidates, again.candidates);
    milanime::engine::shutdown();
    let _ = std::fs::remove_dir_all(dict.parent().unwrap());
}
