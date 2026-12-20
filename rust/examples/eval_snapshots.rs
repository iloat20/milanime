//! 导出中文产品路径输入给 Kotlin 的原始 Rust 快照（snapshot_of：去重 + MAX_CANDIDATES=40，v0.9.96 默认 neural_keyboard+rerank on）。
//! 用法：eval_snapshots <dict_dir> <zh_eval.tsv> <out.tsv>
//! 输出列：category \t input_preedit \t engine_preedit \t candidates('|' 分隔) \t sources(每位数字 0..6 对应候选来源)
use std::path::Path;

fn main() {
    let args: Vec<String> = std::env::args().collect();
    let dict_dir = args.get(1).expect("dict_dir");
    let dataset = args.get(2).expect("dataset");
    let out_path = args.get(3).expect("out");
    let text = std::fs::read_to_string(dataset).expect("read dataset");
    if !milanime::engine::init(dict_dir) { eprintln!("init failed {dict_dir}"); std::process::exit(1); }
    let mut out = String::new();
    out.push_str("# category\tinput\tengine_preedit\tcandidates('|')\tsources(0..6 per candidate)\n");
    for raw in text.lines() {
        let line = raw.trim();
        if line.is_empty() || line.starts_with('#') { continue; }
        let cols: Vec<&str> = line.split('\t').collect();
        if cols.len() < 3 { continue; }
        milanime::engine::reset();
        let mut snap = milanime::engine::UiSnapshot::default();
        for ch in cols[1].chars() {
            if ch == '\'' { continue; }
            snap = milanime::engine::push_key_snapshot(&ch.to_string());
        }
        // 无组字时也取一次最终快照（reset 后未按键的空态）
        if snap.preedit.is_empty() && snap.candidates.is_empty() { snap = milanime::engine::snapshot(); }
        let sources: String = (0..snap.candidates.len())
            .map(|i| char::from(b'0' + snap.sources.get(i).copied().unwrap_or(0).min(9)))
            .collect();
        out.push_str(&format!("{}\t{}\t{}\t{}\t{}\n", cols[0], cols[1], snap.preedit, snap.candidates.join("|"), sources));
    }
    std::fs::write(out_path, out).expect("write snapshots");
    let _ = Path::new(out_path);
    milanime::engine::shutdown();
}
