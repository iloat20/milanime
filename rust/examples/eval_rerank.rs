//! 离线评估重排层：按与构建脚本一致的 FNV 切分，报告 held-out 成对排序准确率与首位一致率。
//! 用法：cargo run --release --example eval_rerank -- <dict_dir> <data.tsv> <model.bin>
use std::fs;

fn is_train(k: &str) -> bool {
    let mut h: u32 = 2166136261;
    for b in k.as_bytes() {
        h ^= *b as u32;
        h = h.wrapping_mul(16777619);
    }
    (h % 5) != 0
}

fn main() {
    let args: Vec<String> = std::env::args().collect();
    let dict_dir = args.get(1).map(String::as_str).unwrap_or("/tmp/milanime-bench/files/dict");
    let data = args.get(2).map(String::as_str).unwrap_or("/tmp/rerank_data.tsv");
    let model = args.get(3).map(String::as_str).unwrap_or("msime-rerank.bin");
    if !milanime::engine::init(dict_dir) {
        eprintln!("engine init failed");
        std::process::exit(1);
    }
    let mut rr = milanime::rerank::Reranker::load(std::path::Path::new(model)).expect("load reranker");
    let text = fs::read_to_string(data).expect("read data");
    let mut train = (0usize, 0usize, 0usize, 0usize); // pair_ok, pair_total, top1_ok, keys
    let mut hold = (0usize, 0usize, 0usize, 0usize);
    for line in text.lines() {
        let parts: Vec<&str> = line.split('\t').collect();
        if parts.len() < 2 {
            continue;
        }
        let key = parts[0];
        let cands = &parts[1..];
        let mut scores = Vec::with_capacity(cands.len());
        for c in cands {
            scores.push(rr.score_candidate(key, "", c).unwrap_or(f32::INFINITY));
        }
        let bucket = if is_train(key) { &mut train } else { &mut hold };
        bucket.3 += 1;
        let mut best = 0usize;
        for j in 1..scores.len() {
            bucket.1 += 1;
            if scores[0] < scores[j] {
                bucket.0 += 1;
            }
            if scores[j] < scores[best] {
                best = j;
            }
        }
        if best == 0 {
            bucket.2 += 1;
        }
        // 清掉 KV 前缀，避免跨 key 复用造成上下文泄漏
        rr.reset_prefix();
    }
    let report = |name: &str, b: (usize, usize, usize, usize)| {
        let (po, pt, to, tk) = b;
        println!(
            "{name}: keys={tk} pair_acc={po}/{pt} ({:.4}) top1_agreement={to}/{tk} ({:.4})",
            po as f64 / pt.max(1) as f64,
            to as f64 / tk.max(1) as f64
        );
    };
    report("train", train);
    report("holdout", hold);
    milanime::engine::shutdown();
}
