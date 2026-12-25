//! 上下文同音词消歧评测：<dict_dir> <dataset.tsv> <report.md> [detail:1]
//! 数据集列：类别<TAB>已上屏上下文<TAB>输入拼音<TAB>期望词（多个用 | 分隔）
//! 走生产同一快照路径：set_rescoring_context(上下文) → 逐键 push_key_snapshot → 取前 8 候选。
use std::collections::BTreeMap;

fn main() {
    let args: Vec<String> = std::env::args().collect();
    let dict_dir = args.get(1).expect("dict_dir");
    let dataset = args.get(2).expect("dataset");
    let report_path = args.get(3).expect("report");
    let detail = args.get(4).map(|s| s == "1").unwrap_or(false);
    let text = std::fs::read_to_string(dataset).expect("read dataset");
    let mut cases = Vec::new();
    for raw in text.lines() {
        let line = raw.trim();
        if line.is_empty() || line.starts_with('#') { continue; }
        let cols: Vec<&str> = line.split('\t').collect();
        if cols.len() < 4 { continue; }
        cases.push((
            cols[0].to_string(),
            cols[1].to_string(),
            cols[2].to_string(),
            cols[3].split('|').map(str::to_string).collect::<Vec<_>>(),
        ));
    }
    if !milanime::engine::init(dict_dir) {
        eprintln!("init failed {dict_dir}");
        std::process::exit(1);
    }
    for probe in ["nihao", "zhongguo", "jintiantianqi"] {
        milanime::engine::reset();
        milanime::engine::set_rescoring_context("");
        for c in probe.chars() { let _ = milanime::engine::push_key_snapshot(&c.to_string()); }
        let _ = milanime::engine::snapshot();
    }
    let mut overall = [0usize; 4];
    let mut bycat: BTreeMap<String, [usize; 4]> = BTreeMap::new();
    let mut detail_out = String::new();
    for (cat, ctx, pre, exp) in &cases {
        milanime::engine::reset();
        milanime::engine::set_rescoring_context(ctx);
        let pre_no_apos: String = pre.chars().filter(|c| *c != '\'').collect();
        let mut snap = milanime::engine::UiSnapshot::default();
        for c in pre_no_apos.chars() {
            snap = milanime::engine::push_key_snapshot(&c.to_string());
        }
        let words: Vec<String> = snap.candidates.iter().take(8).cloned().collect();
        let hit = |n: usize| words.iter().take(n).any(|w| exp.iter().any(|e| e == w));
        let h1 = hit(1); let h5 = hit(5); let h8 = hit(8);
        overall[0] += 1; if h1 { overall[1] += 1 } if h5 { overall[2] += 1 } if h8 { overall[3] += 1 }
        let e = bycat.entry(cat.clone()).or_default();
        e[0] += 1; if h1 { e[1] += 1 } if h5 { e[2] += 1 } if h8 { e[3] += 1 }
        detail_out.push_str(&format!("{}\t{}\t{}\t{}\t{:?}\texp={:?}\n", cat, ctx, pre, if h1 {"T1"} else if h5 {"T5"} else if h8 {"T8"} else {"MISS"}, words, exp));
    }
    let mut out = String::new();
    out.push_str(&format!("# milanime 上下文同音词评测 cases={}\n", cases.len()));
    out.push_str("category\ttotal\ttop1\ttop5\ttop8\ttop1%\ttop5%\ttop8%\n");
    for (c, m) in &bycat {
        out.push_str(&format!("{}\t{}\t{}\t{}\t{}\t{:.1}\t{:.1}\t{:.1}\n", c, m[0], m[1], m[2], m[3], 100.0*m[1] as f64/m[0] as f64, 100.0*m[2] as f64/m[0] as f64, 100.0*m[3] as f64/m[0] as f64));
    }
    out.push_str(&format!("OVERALL\t{}\t{}\t{}\t{}\t{:.1}\t{:.1}\t{:.1}\n", overall[0], overall[1], overall[2], overall[3], 100.0*overall[1] as f64/overall[0] as f64, 100.0*overall[2] as f64/overall[0] as f64, 100.0*overall[3] as f64/overall[0] as f64));
    std::fs::write(report_path, out).expect("write report");
    if detail { print!("{}", detail_out); }
    milanime::engine::shutdown();
}
