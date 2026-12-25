//! 诊断：对独立长上下文评测集输出基线候选与 .gram 打分。
use milanime::engine;
use msime_engine::octagram::{GramConfig, GramDb};
use std::path::Path;
fn main() {
    let args: Vec<String> = std::env::args().collect();
    let dict = &args[1];
    let dataset = &args[2];
    let gram_path = Path::new(dict).join("qwen14b-zh-hans.gram");
    assert!(engine::init(dict), "init failed");
    let gram = GramDb::shared(&gram_path).expect("gram");
    let cfg = GramConfig { collocation_max_length: 8, collocation_min_length: 4, ..GramConfig::default() };
    for (c,w) in [("今天天气","预报"),("今天天气","预报员"),("量化交易","量"),("量化交易","亮"),("年轻人是国家的","栋梁"),("年轻人是国家的","度量"),("会议由张经理","主持"),("会议","记录"),("会议","经理")] {
        println!("PROBE {c} + {w} => {}", gram.query(c, w, false, &cfg));
    }
    let text = std::fs::read_to_string(dataset).unwrap();
    let (mut total, mut hits) = (0usize, 0usize);
    for raw in text.lines() {
        let line = raw.trim();
        if line.is_empty() || line.starts_with('#') { continue; }
        let cols: Vec<&str> = line.split('\t').collect();
        if cols.len() < 4 { continue; }
        let (ctx, pre, exp) = (cols[1], cols[2].replace('\'', ""), cols[3]);
        engine::reset(); engine::set_rescoring_context(ctx);
        let mut snap = engine::UiSnapshot::default();
        for c in pre.chars() { snap = engine::push_key_snapshot(&c.to_string()); }
        let words: Vec<String> = snap.candidates.iter().take(8).cloned().collect();
        total += 1;
        if words.first().map(|w| w == exp).unwrap_or(false) { hits += 1; continue; }
        let mut scores: Vec<(String, f64)> = words.iter().map(|w| (w.clone(), gram.query(ctx, w, false, &cfg))).collect();
        scores.sort_by(|a,b| b.1.partial_cmp(&a.1).unwrap_or(std::cmp::Ordering::Equal));
        println!("CTX={ctx} EXP={exp} BASE={words:?} GRAM={scores:?}");
    }
    println!("baseline {hits}/{total}");
    engine::shutdown();
}
