//! 诊断/AB 评测：走生产同一全局引擎路径（含 mixed_candidates、第一页 4 行、msime-rerank 重排开关），
//! 用于对比 rerank on/off 与定位失败样例。参数：<dict_dir> <dataset> <report> <rerank:on|off> [detail:1] [idle:1]
//! 传 idle=1 时在最后一次按键后按真机防抖/轮询调用 poll_rescoring()，统计停顿后整句重排的最终候选；
//! 不传时统计最后一次按键的即时快照（快速回归基线）。
use std::collections::BTreeMap;
use std::time::Instant;

fn main() {
    let args: Vec<String> = std::env::args().collect();
    let dict_dir = args.get(1).expect("dict_dir");
    let dataset = args.get(2).expect("dataset");
    let report_path = args.get(3).expect("report");
    let rerank_on = args.get(4).map(|s| s != "off").unwrap_or(true);
    let detail = args.get(5).map(|s| s == "1").unwrap_or(false);
    let idle = args.get(6).map(|s| s == "1").unwrap_or(false);
    let text = std::fs::read_to_string(dataset).expect("read dataset");
    let mut cases = Vec::new();
    for raw in text.lines() {
        let line = raw.trim();
        if line.is_empty() || line.starts_with('#') { continue; }
        let cols: Vec<&str> = line.split('\t').collect();
        if cols.len() < 3 { continue; }
        cases.push((cols[0].to_string(), cols[1].to_string(), cols[2].split('|').map(str::to_string).collect::<Vec<_>>()));
    }
    let _ = milanime::engine::set_neural_rerank_enabled(rerank_on);
    if !milanime::engine::init(dict_dir) { eprintln!("init failed {dict_dir}"); std::process::exit(1); }
    // 预热
    for probe in ["nihao", "zhongguo", "jintiantianqi"] {
        milanime::engine::reset();
        for c in probe.chars() { let _ = milanime::engine::push_key_snapshot(&c.to_string()); }
        let _ = milanime::engine::snapshot();
    }
    let mut overall = [0usize; 4]; // total top1 top5 top8
    let mut bycat: BTreeMap<String, [usize; 4]> = BTreeMap::new();
    let mut lat = Vec::new();
    let mut detail_out = String::new();
    for (cat, pre, exp) in &cases {
        milanime::engine::reset();
        let t0 = Instant::now();
        let pre_no_apos: String = pre.chars().filter(|c| *c != '\'').collect();
        let mut snap = milanime::engine::UiSnapshot::default();
        for c in pre_no_apos.chars() {
            snap = milanime::engine::push_key_snapshot(&c.to_string());
        }
        lat.push(t0.elapsed().as_secs_f64() * 1000.0);
        if idle {
            // 与 Android 宿主相同：按键后等待 80ms 防抖，再以 20ms 轮询 poll_rescoring()。
            std::thread::sleep(std::time::Duration::from_millis(85));
            let deadline = Instant::now() + std::time::Duration::from_secs(10);
            loop {
                let status = milanime::engine::poll_rescoring();
                if status == 1 || status == -1 || Instant::now() >= deadline {
                    snap = milanime::engine::snapshot();
                    break;
                }
                std::thread::sleep(std::time::Duration::from_millis(20));
            }
        }
        let words: Vec<String> = snap.candidates.iter().take(8).cloned().collect();
        let hit = |n: usize| words.iter().take(n).any(|w| exp.iter().any(|e| e == w));
        let h1 = hit(1); let h5 = hit(5); let h8 = hit(8);
        overall[0]+=1; if h1 {overall[1]+=1} if h5 {overall[2]+=1} if h8 {overall[3]+=1}
        let e = bycat.entry(cat.clone()).or_default(); e[0]+=1; if h1 {e[1]+=1} if h5 {e[2]+=1} if h8 {e[3]+=1}
        detail_out.push_str(&format!("{}\t{}\t{}\t{}\t{:?}\texp={:?}\n", cat, pre, if h1 {"T1"} else if h5 {"T5"} else if h8 {"T8"} else {"MISS"}, snap.preedit, words, exp));
    }
    lat.sort_by(|a,b| a.partial_cmp(b).unwrap());
    let pct = |p: f64| lat[((lat.len() as f64 -1.0)*p).round() as usize];
    let mut out = String::new();
    out.push_str(&format!("# milanime 产品路径引擎评测 rerank={} cases={}\n", if rerank_on {"ON"} else {"OFF"}, cases.len()));
    out.push_str("category\ttotal\ttop1\ttop5\ttop8\ttop1%\ttop5%\ttop8%\n");
    for (c,m) in &bycat { out.push_str(&format!("{}\t{}\t{}\t{}\t{}\t{:.1}\t{:.1}\t{:.1}\n", c,m[0],m[1],m[2],m[3],100.0*m[1] as f64/m[0] as f64,100.0*m[2] as f64/m[0] as f64,100.0*m[3] as f64/m[0] as f64)); }
    out.push_str(&format!("OVERALL\t{}\t{}\t{}\t{}\t{:.1}\t{:.1}\t{:.1}\n", overall[0],overall[1],overall[2],overall[3],100.0*overall[1] as f64/overall[0] as f64,100.0*overall[2] as f64/overall[0] as f64,100.0*overall[3] as f64/overall[0] as f64));
    out.push_str(&format!("latency_ms/case: min={:.3} p50={:.3} p95={:.3} p99={:.3} max={:.3}\n", lat[0], pct(0.5), pct(0.95), pct(0.99), lat[lat.len()-1]));
    let (loaded, enabled, calls, scored, reranked, positive, min_s, max_s, last_m, max_m) = milanime::engine::rerank_diagnostics();
    out.push_str(&format!("rerank_diag loaded={loaded} enabled={enabled} calls={calls} scored={scored} reranked={reranked} positive_margin={positive} last_score_range=[{min_s:.4},{max_s:.4}] last_best_margin={last_m:.4} max_best_margin={max_m:.4}\n"));
    std::fs::write(report_path, out).expect("write report");
    if detail { print!("{}", detail_out); }
    milanime::engine::shutdown();
}
