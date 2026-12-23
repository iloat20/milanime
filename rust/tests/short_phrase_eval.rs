//! v0.9.154 万象思路：用 3–4 字短词评测集验证整句/词格排序，重点看 Top1/Top5。
use std::path::{Path, PathBuf};

fn setup_dict() -> (PathBuf, PathBuf) {
    let src = Path::new(env!("CARGO_MANIFEST_DIR")).join("../app/src/main/assets/dict");
    let work = std::env::temp_dir().join(format!("milanime-short-eval-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&work);
    let dict = work.join("dict");
    std::fs::create_dir_all(&dict).unwrap();
    for entry in std::fs::read_dir(&src).unwrap() {
        let entry = entry.unwrap();
        if !entry.file_type().unwrap().is_file() { continue; }
        let name = entry.file_name().to_string_lossy().to_string();
        if name.ends_with(".db") || name.ends_with(".qj") || name.ends_with(".bin") || name.ends_with(".safetensors") {
            std::fs::copy(entry.path(), dict.join(&name)).unwrap();
        }
    }
    (work, dict)
}

#[test]
fn three_and_four_char_short_phrases_meet_quality_gate() {
    let (work, dict) = setup_dict();
    assert!(milanime::engine::init(dict.to_str().unwrap()), "engine init failed");
    let path = Path::new(env!("CARGO_MANIFEST_DIR")).join("../eval/short_phrases_v09154.tsv");
    let raw = std::fs::read_to_string(&path).unwrap_or_else(|e| panic!("read {}: {e}", path.display()));
    let mut total = 0usize;
    let mut top1 = 0usize;
    let mut top5 = 0usize;
    let mut misses: Vec<String> = Vec::new();
    for line in raw.lines() {
        let line = line.trim();
        if line.is_empty() || line.starts_with('#') { continue; }
        let mut it = line.split('\t');
        let (Some(code), Some(expected)) = (it.next(), it.next()) else { continue };
        milanime::engine::reset();
        let mut snap = milanime::engine::UiSnapshot::default();
        for ch in code.chars() {
            snap = milanime::engine::push_key_snapshot(&ch.to_string());
        }
        total += 1;
        let rank = snap.candidates.iter().position(|w| w == expected);
        if rank == Some(0) { top1 += 1; }
        if matches!(rank, Some(0..=4)) { top5 += 1; } else {
            misses.push(format!("{code}\t{expected}\tTop8={:?}", snap.candidates.iter().take(8).collect::<Vec<_>>()));
        }
    }
    let report = format!(
        "short_phrases total={total} top1={top1} ({:.1}%) top5={top5} ({:.1}%)\nmisses:\n{}\n",
        top1 as f64 * 100.0 / total as f64,
        top5 as f64 * 100.0 / total as f64,
        misses.join("\n")
    );
    println!("{report}");
    let _ = std::fs::write(
        Path::new(env!("CARGO_MANIFEST_DIR")).join("../eval/eval_short_phrases_v0.9.154.txt"),
        &report,
    );
    assert!(total >= 40, "短词评测集过小: {total}");
    assert!(
        top1 * 100 >= total * 90,
        "3–4 字短词 Top1 门槛 90%，实际 {top1}/{total}\n{report}"
    );
    assert!(
        top5 * 100 >= total * 95,
        "3–4 字短词 Top5 门槛 95%，实际 {top5}/{total}\n{report}"
    );
    milanime::engine::shutdown();
    let _ = std::fs::remove_dir_all(work);
}
