//! 候选质量/纠错诊断（仅开发机使用，不进入 APK）。
//! 用法: cargo run --release --offline --example quality_probe -- <dict_dir> <pinyin...>
//! 复刻真机链路：逐字母 push -> snapshot -> probe_auto_correction -> set_correction_words -> snapshot。
use milanime::engine;

fn main() {
    let args: Vec<String> = std::env::args().collect();
    let dict_dir = args.get(1).expect("dict_dir");
    let probes: Vec<String> = args.iter().skip(2).cloned().collect();
    assert!(!probes.is_empty(), "至少一个拼音");
    assert!(engine::init(dict_dir), "init failed: {dict_dir}");
    for probe in probes {
        engine::reset();
        let mut snap = engine::UiSnapshot::default();
        for ch in probe.chars().filter(|c| *c != '\'') {
            snap = engine::push_key_snapshot(&ch.to_string());
        }
        let pre = snap.preedit.clone();
        let variants = milanime::correction::generate_variants(&pre, milanime::correction::RULE_ALL);
        let corr = engine::probe_auto_correction("");
        let words: Vec<String> = corr.iter().skip(1).take(4).cloned().collect();
        if !words.is_empty() {
            engine::set_correction_words(pre.clone(), words.clone());
            snap = engine::snapshot();
        }
        let multi = snap.candidates.iter().filter(|w| w.chars().count() >= 2).count();
        let single = snap.candidates.len().saturating_sub(multi);
        println!("[{probe}] preedit={pre} variants={variants:?} corr={corr:?} -> {multi} 词 / {single} 单字");
        let items: Vec<String> = snap
            .candidates
            .iter()
            .zip(snap.sources.iter())
            .take(40)
            .map(|(w, s)| format!("{w}({s})"))
            .collect();
        println!("  {}", items.join(" "));
        engine::set_correction_words(String::new(), Vec::new());
    }
    engine::shutdown();
}
