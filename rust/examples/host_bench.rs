//! 轻量 host 基准：测量 push_key_snapshot 单键延迟分布（P50 / P95 / P99），不引入额外依赖。
//! 用法：cargo run --release --example host_bench -- <dict_dir> <拼音串> <轮数>
//! 注意：这是开发机基线；真机 FrameTimeline/Perfetto 基线见 scripts/perf-baseline.sh。

use std::time::Instant;

fn percentile(values: &mut [u128], p: f64) -> u128 {
    if values.is_empty() {
        return 0;
    }
    values.sort_unstable();
    let idx = ((values.len() - 1) as f64 * p).round() as usize;
    values[idx]
}

fn main() {
    let args: Vec<String> = std::env::args().collect();
    let dict_dir = args.get(1).map(String::as_str).unwrap_or("/tmp/dicttest/files/dict");
    let text = args.get(2).map(String::as_str).unwrap_or("nihao");
    let rounds: usize = args.get(3).and_then(|s| s.parse().ok()).unwrap_or(300);

    if !miniime::engine::init(dict_dir) {
        eprintln!("init failed: {dict_dir}");
        std::process::exit(1);
    }

    let mut key_us: Vec<u128> = Vec::with_capacity(rounds * text.len());
    let mut rerank_us: Vec<u128> = Vec::with_capacity(rounds * text.len());
    let mut prev_reused = 0u64;
    let mut prev_computed = 0u64;
    let mut prev_reranked = 0u64;
    // 预热，避免首次绑定/缓存建立计入统计
    for _ in 0..20 {
        for ch in text.chars() {
            let _ = miniime::engine::push_key_snapshot(&ch.to_string());
        }
        miniime::engine::reset();
    }

    let total = Instant::now();
    for _ in 0..rounds {
        for ch in text.chars() {
            let t0 = Instant::now();
            let snap = miniime::engine::push_key_snapshot(&ch.to_string());
            key_us.push(t0.elapsed().as_micros());
            let (p_us, s_us, reused, computed, reranked) = miniime::engine::rerank_metrics();
            rerank_us.push((p_us + s_us) as u128);
            prev_reused = reused;
            prev_computed = computed;
            prev_reranked = reranked;
            std::hint::black_box(snap.candidates.len());
        }
        miniime::engine::reset();
    }
    let elapsed_ms = total.elapsed().as_millis();

    let mut sorted = key_us.clone();
    let p50 = percentile(&mut sorted, 0.50);
    let p95 = percentile(&mut sorted, 0.95);
    let p99 = percentile(&mut sorted, 0.99);
    let max = *sorted.last().unwrap_or(&0);
    let avg = key_us.iter().sum::<u128>() as f64 / key_us.len().max(1) as f64;
    let mut rsorted = rerank_us.clone();
    let rp50 = percentile(&mut rsorted, 0.50);
    let rp99 = percentile(&mut rsorted, 0.99);

    println!(
        "text={text} rounds={rounds} keys={} avg={:.1}us p50={}us p95={}us p99={}us max={}us total={}ms",
        key_us.len(),
        avg,
        p50,
        p95,
        p99,
        max,
        elapsed_ms
    );
    println!(
        "rerank: p50={}us p99={}us prefix_kv_reused={} computed={} reranked_snapshots={}",
        rp50, rp99, prev_reused, prev_computed, prev_reranked
    );
    miniime::engine::shutdown();
}
