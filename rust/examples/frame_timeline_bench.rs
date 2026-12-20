//! 主机侧确定性流畅性回归夹具：用真实引擎每键耗时驱动虚拟 FrameTimeline（120Hz/60Hz vsync 网格），
//! 输出每键与帧呈现延迟的 P50/P99、掉帧率 JSON，供 scripts/perf-regression.sh 做分位数门禁。
//! 注意：这不是真机 Perfetto 轨迹；真机 FrameTimeline/Perfetto 采集见 scripts/perf-baseline.sh（需 adb 设备）。

use std::time::Instant;

fn percentile(values: &mut [f64], p: f64) -> f64 {
    if values.is_empty() {
        return 0.0;
    }
    values.sort_by(|a, b| a.partial_cmp(b).unwrap());
    let idx = ((values.len() - 1) as f64 * p).round() as usize;
    values[idx]
}

struct Timeline {
    interval_us: f64,
    latencies: Vec<f64>,
    jank: usize,
}

impl Timeline {
    fn new(interval_us: f64, cap: usize) -> Self {
        Self { interval_us, latencies: Vec::with_capacity(cap), jank: 0 }
    }

    fn record(&mut self, arrival_us: f64, engine_done_us: f64) {
        // 下一次 vsync 提交；输入→呈现超过一个帧间隔即记为 FrameTimeline deadline miss。
        let next_vsync = ((engine_done_us / self.interval_us).ceil() * self.interval_us).max(arrival_us + 1.0);
        let latency = next_vsync - arrival_us;
        if latency > self.interval_us + 1.0 {
            self.jank += 1;
        }
        self.latencies.push(latency);
    }

    fn report(&mut self) -> String {
        let n = self.latencies.len();
        let mut sorted = self.latencies.clone();
        let p50 = percentile(&mut sorted, 0.50);
        let p95 = percentile(&mut sorted, 0.95);
        let p99 = percentile(&mut sorted, 0.99);
        let max = *sorted.last().unwrap_or(&0.0);
        let jank_rate = if n == 0 { 0.0 } else { self.jank as f64 / n as f64 };
        format!(
            "{{\"interval_us\":{:.0},\"samples\":{},\"present_p50_us\":{:.1},\"present_p95_us\":{:.1},\"present_p99_us\":{:.1},\"present_max_us\":{:.1},\"jank_frames\":{},\"jank_rate\":{:.4}}}",
            self.interval_us, n, p50, p95, p99, max, self.jank, jank_rate
        )
    }
}

fn main() {
    let args: Vec<String> = std::env::args().collect();
    let dict_dir = args.get(1).map(String::as_str).unwrap_or("/tmp/milanime-bench/files/dict");
    let rounds: usize = args.get(2).and_then(|s| s.parse().ok()).unwrap_or(120);
    let words_arg = args.get(3).cloned().unwrap_or_else(|| "nihao,zhongguo,women,pingguo,shijie".to_string());
    let words: Vec<&str> = words_arg.split(',').filter(|s| !s.is_empty()).collect();
    if !milanime::engine::init(dict_dir) {
        eprintln!("init failed: {dict_dir}");
        std::process::exit(1);
    }
    // 预热全部词，避免首次加载词典/bigram 的一次性冷启动进入分位数
    for _ in 0..20 {
        for w in &words {
            for ch in w.chars() {
                let _ = milanime::engine::push_key_snapshot(&ch.to_string());
            }
            milanime::engine::reset();
        }
    }
    let mut key_us: Vec<f64> = Vec::new();
    let mut rerank_us: Vec<f64> = Vec::new();
    let mut t120 = Timeline::new(1_000_000.0 / 120.0, rounds * 32);
    let mut t60 = Timeline::new(1_000_000.0 / 60.0, rounds * 32);
    // 以 10 键/秒的人类快打节奏推进到达时间，让 vsync 相位由真实引擎耗时决定。
    let mut arrival_us = 0.0f64;
    let mut max_reused = 0u64;
    let mut max_computed = 0u64;
    let mut max_reranked = 0u64;
    for _ in 0..rounds {
        for w in &words {
            for ch in w.chars() {
                let s = ch.to_string();
                let t0 = Instant::now();
                let snap = milanime::engine::push_key_snapshot(&s);
                let us = t0.elapsed().as_secs_f64() * 1e6;
                key_us.push(us);
                arrival_us += 100_000.0;
                let done = arrival_us + us;
                t120.record(arrival_us, done);
                t60.record(arrival_us, done);
                let (p_us, s_us, reused, computed, reranked) = milanime::engine::rerank_metrics();
                rerank_us.push((p_us + s_us) as f64);
                max_reused = max_reused.max(reused);
                max_computed = max_computed.max(computed);
                max_reranked = max_reranked.max(reranked);
                std::hint::black_box(snap.candidates.len());
            }
            milanime::engine::reset();
        }
    }
    let mut ks = key_us.clone();
    let kp50 = percentile(&mut ks, 0.50);
    let kp95 = percentile(&mut ks, 0.95);
    let kp99 = percentile(&mut ks, 0.99);
    let kmax = *ks.last().unwrap_or(&0.0);
    let mut rs = rerank_us.clone();
    let rp50 = percentile(&mut rs, 0.50);
    let rp99 = percentile(&mut rs, 0.99);
    println!(
        "{{\"schema\":\"milanime-host-frame-baseline-v1\",\"host\":\"x86_64-linux\",\"words\":\"{}\",\"rounds\":{},\"keys\":{},\"engine_key_us\":{{\"samples\":{},\"p50\":{:.1},\"p95\":{:.1},\"p99\":{:.1},\"max\":{:.1}}},\"rerank_score_us\":{{\"p50\":{:.1},\"p99\":{:.1}}},\"kv\":{{\"prefix_reused\":{},\"prefix_computed\":{},\"reranked_snapshots\":{}}},\"frame_timeline\":{{\"120hz\":{},\"60hz\":{}}}}}",
        words_arg,
        rounds,
        key_us.len(),
        key_us.len(),
        kp50,
        kp95,
        kp99,
        kmax,
        rp50,
        rp99,
        max_reused,
        max_computed,
        max_reranked,
        t120.report(),
        t60.report()
    );
    milanime::engine::shutdown();
}
