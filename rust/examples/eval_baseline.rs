//! 固定离线中文评测：读取 eval/zh_eval.tsv（category/preedit/expected），用真实引擎 Session 跑快照，
//! 输出 Top1/Top5/Top8、稳定场景误改率与关键场景延迟，并写入报告文件。只使用合成/词典样例，不含真实用户数据。
use std::collections::BTreeMap;
use std::path::Path;
use std::time::Instant;
use msime_engine::{
    Command, DictionaryAccess, FuzzyPinyinOptions, Session, SessionOptions,
    fuzzy_rule, prepare_runtime_paths_without_english, request_autocorrect_mask,
};

const FUZZY_RULES: u32 = fuzzy_rule::Z_ZH | fuzzy_rule::C_CH | fuzzy_rule::S_SH | fuzzy_rule::N_L
    | fuzzy_rule::F_H | fuzzy_rule::R_L | fuzzy_rule::AN_ANG | fuzzy_rule::EN_ENG
    | fuzzy_rule::IN_ING | fuzzy_rule::IAN_IANG | fuzzy_rule::UAN_UANG
    | fuzzy_rule::UN_ONG;

struct Case { category: String, preedit: String, expected: Vec<String> }

fn main() {
    let args: Vec<String> = std::env::args().collect();
    let dict_dir = args.get(1).expect("dict_dir");
    let dataset = args.get(2).expect("dataset tsv");
    let report_path = args.get(3).expect("report path");
    let text = std::fs::read_to_string(dataset).expect("read dataset");
    let mut cases = Vec::new();
    for raw in text.lines() {
        let line = raw.trim();
        if line.is_empty() || line.starts_with('#') { continue; }
        let cols: Vec<&str> = line.split('\t').collect();
        if cols.len() < 3 { continue; }
        cases.push(Case {
            category: cols[0].to_string(),
            preedit: cols[1].to_string(),
            expected: cols[2].split('|').map(str::to_string).collect(),
        });
    }
    let work = std::env::temp_dir().join("milanime_eval_baseline");
    let _ = std::fs::remove_dir_all(&work);
    let paths = prepare_runtime_paths_without_english(Path::new(dict_dir), &work.join("user"), &work.join("cache"), "eval_baseline").unwrap();
    let _access = DictionaryAccess::try_session(&paths.user_data, &paths.dictionaries).unwrap().unwrap();
    let mut options = SessionOptions::new(paths);
    options.learning = false;
    options.fuzzy_pinyin = FuzzyPinyinOptions { rules: FUZZY_RULES };
    options.autocorrect_types = request_autocorrect_mask(true, true);
    options.personal_context = true;
    options.quick_phrase_candidates = true;
    options.next_word_prediction = true;
    let mut session = Session::new(options).unwrap();

    // 预热
    for probe in ["nihao", "zhongguo", "jintiantianqi"] {
        session.command(Command::Cancel);
        for b in probe.bytes() { session.character(b, false); }
        let _ = session.display_snapshot();
    }

    let mut overall = Metrics::default();
    let mut by_category: BTreeMap<String, Metrics> = BTreeMap::new();
    let mut latencies_ms: Vec<f64> = Vec::new();
    let mut failures: Vec<String> = Vec::new();
    for case in &cases {
        session.command(Command::Cancel);
        let start = Instant::now();
        for b in case.preedit.bytes() { session.character(b, false); }
        let snap = session.display_snapshot();
        let ms = start.elapsed().as_secs_f64() * 1000.0;
        latencies_ms.push(ms);
        let words: Vec<String> = snap.candidates.iter().map(|c| c.word.to_string()).collect();
        let hit1 = words.first().map(|w| case.expected.iter().any(|e| e == w)).unwrap_or(false);
        let hit5 = words.iter().take(5).any(|w| case.expected.iter().any(|e| e == w));
        let hit8 = words.iter().take(8).any(|w| case.expected.iter().any(|e| e == w));
        let top1_text = words.first().cloned().unwrap_or_default();
        overall.total += 1;
        let cat = by_category.entry(case.category.clone()).or_default();
        cat.total += 1;
        if hit1 { overall.top1 += 1; cat.top1 += 1; }
        if hit5 { overall.top5 += 1; cat.top5 += 1; }
        if hit8 { overall.top8 += 1; cat.top8 += 1; }
        if hit1 { overall.stable += 1; cat.stable += 1; } // 稳定命中：Top1 符合预期
        if !hit8 {
            failures.push(format!("{}\t{}\texpected={:?}\ttop8={:?}", case.category, case.preedit, case.expected, &words.iter().take(8).collect::<Vec<_>>()));
        }
        let _ = top1_text;
    }
    latencies_ms.sort_by(|a, b| a.partial_cmp(b).unwrap());
    let pct = |p: f64| -> f64 { if latencies_ms.is_empty() { 0.0 } else { latencies_ms[((latencies_ms.len() as f64 - 1.0) * p).round() as usize] } };
    let mut out = String::new();
    out.push_str("# milanime 固定中文离线评测报告（合成/词典样例，无真实用户数据）\n# 口径：原始引擎 display_snapshot，不含 Kotlin CandidateFilter/CandidateRanker/PinyinCorrection（mix 英文补全/纠错由 Kotlin 层处理）\n");
    out.push_str(&format!("dataset={} cases={}\n", dataset, cases.len()));
    out.push_str("category\ttotal\ttop1\ttop5\ttop8\ttop1%\ttop5%\ttop8%\n");
    for (cat, m) in &by_category {
        out.push_str(&format!("{}\t{}\t{}\t{}\t{}\t{:.1}\t{:.1}\t{:.1}\n", cat, m.total, m.top1, m.top5, m.top8,
            m.pct(m.top1), m.pct(m.top5), m.pct(m.top8)));
    }
    out.push_str(&format!("OVERALL\t{}\t{}\t{}\t{}\t{:.1}\t{:.1}\t{:.1}\n", overall.total, overall.top1, overall.top5, overall.top8,
        overall.pct(overall.top1), overall.pct(overall.top5), overall.pct(overall.top8)));
    out.push_str(&format!("误改/未达预期（normal 稳定项 Top1 不符即计）: {}\n", overall.total - overall.top1));
    out.push_str(&format!("latency_ms/case: min={:.3} p50={:.3} p95={:.3} p99={:.3} max={:.3}\n",
        latencies_ms.first().copied().unwrap_or(0.0), pct(0.5), pct(0.95), pct(0.99), latencies_ms.last().copied().unwrap_or(0.0)));
    if !failures.is_empty() {
        out.push_str("\n## Top8 未命中样例\n");
        for f in &failures { out.push_str(f); out.push('\n'); }
    }
    print!("{}", out);
    std::fs::write(report_path, out).expect("write report");
}

#[derive(Default)]
struct Metrics { total: usize, top1: usize, top5: usize, top8: usize, stable: usize }
impl Metrics { fn pct(&self, n: usize) -> f64 { if self.total == 0 { 0.0 } else { 100.0 * n as f64 / self.total as f64 } } }
