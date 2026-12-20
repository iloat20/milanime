//! v0.9.98 端到端“丝滑度”host 基准（非真机）：
//! 覆盖按键→快照、重复快照刷新、选词上屏、退格、单字展开、快速连打、主线程单帧预算超标与每键分配。
//! 用法：cargo run --release --example smooth_bench -- <dict_dir> [rounds] [mode=baseline|after]
//! 输出 TSV 行，便于脚本汇总到 eval/eval_smoothness_host_*.txt。

use std::alloc::{GlobalAlloc, Layout, System};
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::Instant;

struct CountingAlloc;
static ALLOC_COUNT: AtomicU64 = AtomicU64::new(0);
static ALLOC_BYTES: AtomicU64 = AtomicU64::new(0);
unsafe impl GlobalAlloc for CountingAlloc {
    unsafe fn alloc(&self, layout: Layout) -> *mut u8 {
        ALLOC_COUNT.fetch_add(1, Ordering::Relaxed);
        ALLOC_BYTES.fetch_add(layout.size() as u64, Ordering::Relaxed);
        unsafe { System.alloc(layout) }
    }
    unsafe fn alloc_zeroed(&self, layout: Layout) -> *mut u8 {
        ALLOC_COUNT.fetch_add(1, Ordering::Relaxed);
        ALLOC_BYTES.fetch_add(layout.size() as u64, Ordering::Relaxed);
        unsafe { System.alloc_zeroed(layout) }
    }
    unsafe fn realloc(&self, ptr: *mut u8, layout: Layout, new_size: usize) -> *mut u8 {
        ALLOC_COUNT.fetch_add(1, Ordering::Relaxed);
        ALLOC_BYTES.fetch_add(new_size as u64, Ordering::Relaxed);
        unsafe { System.realloc(ptr, layout, new_size) }
    }
    unsafe fn dealloc(&self, ptr: *mut u8, layout: Layout) {
        unsafe { System.dealloc(ptr, layout) }
    }
}
#[global_allocator]
static GLOBAL_ALLOC: CountingAlloc = CountingAlloc;

fn alloc_snapshot() -> (u64, u64) {
    (ALLOC_COUNT.load(Ordering::Relaxed), ALLOC_BYTES.load(Ordering::Relaxed))
}

fn pct(v: &mut [u128], p: f64) -> u128 {
    if v.is_empty() { return 0; }
    v.sort_unstable();
    let i = (((v.len() - 1) as f64) * p).round() as usize;
    v[i]
}

struct Stat {
    name: &'static str,
    n: usize,
    p50: u128,
    p95: u128,
    p99: u128,
    max: u128,
    avg: f64,
    over_8_3: usize,
    over_16_6: usize,
    alloc_per: f64,
    bytes_per: f64,
}

fn summarize(name: &'static str, mut us: Vec<u128>, alloc_n: u64, alloc_b: u64) -> Stat {
    let n = us.len();
    let avg = if n > 0 { us.iter().sum::<u128>() as f64 / n as f64 } else { 0.0 };
    let over_8_3 = us.iter().filter(|&&x| x > 8300).count();
    let over_16_6 = us.iter().filter(|&&x| x > 16600).count();
    let (p50, p95, p99, max) = (pct(&mut us, 0.50), pct(&mut us, 0.95), pct(&mut us, 0.99), pct(&mut us, 1.0));
    Stat {
        name, n, p50, p95, p99, max, avg, over_8_3, over_16_6,
        alloc_per: if n > 0 { alloc_n as f64 / n as f64 } else { 0.0 },
        bytes_per: if n > 0 { alloc_b as f64 / n as f64 } else { 0.0 },
    }
}

fn print_stat(s: &Stat) {
    println!(
        "metric={}\tn={}\tavg_us={:.1}\tp50_us={}\tp95_us={}\tp99_us={}\tmax_us={}\tover_8.3ms={}\tover_16.6ms={}\talloc_per_op={:.1}\tbytes_per_op={:.0}",
        s.name, s.n, s.avg, s.p50, s.p95, s.p99, s.max, s.over_8_3, s.over_16_6, s.alloc_per, s.bytes_per
    );
}

fn type_text(text: &str) {
    for ch in text.chars() {
        let key = ch.to_string();
        let _ = milaniem::engine::push_key_snapshot_with(&key, |s| std::hint::black_box(s.candidates.len()));
    }
}

fn main() {
    let args: Vec<String> = std::env::args().collect();
    let dict_dir = args.get(1).map(String::as_str).unwrap_or("/tmp/dicttest/files/dict");
    let rounds: usize = args.get(2).and_then(|s| s.parse().ok()).unwrap_or(50);
    let t_init = Instant::now();
    if !milaniem::engine::init(dict_dir) {
        eprintln!("init failed: {dict_dir}");
        std::process::exit(1);
    }
    println!("# smooth_bench init_ms={} rounds={}", t_init.elapsed().as_millis(), rounds);

    // Warmup 20 rounds (model/rerank/dictionary page cache), mirrors host_bench.
    for _ in 0..20 {
        for text in ["nihao", "zhonggou", "jintiantianqizhenhaowomenyiqichukuaiba", "d"] {
            type_text(text);
            milaniem::engine::reset();
        }
    }

    // 1) 逐键输入延迟 + 分配
    for (label, text) in [
        ("key_nihao", "nihao"),
        ("key_zhonggou", "zhonggou"),
        ("key_long", "jintiantianqizhenhaowomenyiqichukuaiba"),
        ("key_single_d", "d"),
    ] {
        let mut us = Vec::with_capacity(rounds * text.len());
        let mut an = 0u64;
        let mut ab = 0u64;
        for _ in 0..rounds {
            milaniem::engine::reset();
            for ch in text.chars() {
                let key = ch.to_string();
                let (n0, b0) = alloc_snapshot();
                let t0 = Instant::now();
                let _ = milaniem::engine::push_key_snapshot_with(&key, |s| std::hint::black_box(s.candidates.len()));
                us.push(t0.elapsed().as_micros());
                let (n1, b1) = alloc_snapshot();
                an += n1.saturating_sub(n0);
                ab += b1.saturating_sub(b0);
            }
        }
        print_stat(&summarize(label, us, an, ab));
        if label == "key_single_d" {
            // 单字展开 40 候选快照 count（只报告一次）
            milaniem::engine::reset();
            let _ = milaniem::engine::push_key_snapshot_with("d", |s| {
                println!("single_d_candidates={}", s.candidates.len());
                s.candidates.len()
            });
        }
    }

    // 2) 重复快照刷新（UI 重复取同一状态；模拟候选栏 refresh/snapshot JNI 重复请求）
    for (label, text) in [("repeat_snapshot_nihao", "nihao"), ("repeat_snapshot_zhonggou", "zhonggou"), ("repeat_snapshot_single_d", "d")] {
        let mut us = Vec::with_capacity(rounds * 20);
        let mut an = 0u64;
        let mut ab = 0u64;
        for _ in 0..rounds {
            milaniem::engine::reset();
            type_text(text);
            for _ in 0..20 {
                let (n0, b0) = alloc_snapshot();
                let t0 = Instant::now();
                let _ = milaniem::engine::snapshot_with(|s| std::hint::black_box(s.candidates.len()));
                us.push(t0.elapsed().as_micros());
                let (n1, b1) = alloc_snapshot();
                an += n1.saturating_sub(n0);
                ab += b1.saturating_sub(b0);
            }
        }
        print_stat(&summarize(label, us, an, ab));
    }

    // 3) 选词上屏：type -> select display 0 -> 返回上屏文本 + 选后快照（含联想/剩余组字刷新）
    {
        let mut us = Vec::with_capacity(rounds * 3);
        let mut an = 0u64;
        let mut ab = 0u64;
        for _ in 0..rounds {
            milaniem::engine::reset();
            type_text("nihao");
            for idx in [0usize, 0, 0] {
                let (n0, b0) = alloc_snapshot();
                let t0 = Instant::now();
                let (text, snap) = milaniem::engine::select_snapshot(idx);
                us.push(t0.elapsed().as_micros());
                std::hint::black_box((text.len(), snap.candidates.len()));
                let (n1, b1) = alloc_snapshot();
                an += n1.saturating_sub(n0);
                ab += b1.saturating_sub(b0);
                // 只有第 1 次是真实选词；后续状态已清空时 select 仅作为空态快照路径对照。
                if text.is_empty() { break; }
            }
        }
        print_stat(&summarize("select_commit_nihao", us, an, ab));
    }

    // 4) 退格延迟：type -> backspace 快照（不重置）
    {
        let mut us = Vec::with_capacity(rounds * 3);
        let mut an = 0u64;
        let mut ab = 0u64;
        for _ in 0..rounds {
            milaniem::engine::reset();
            type_text("nihao");
            for _ in 0..3 {
                let (n0, b0) = alloc_snapshot();
                let t0 = Instant::now();
                let _ = milaniem::engine::push_key_snapshot_with("backspace", |s| std::hint::black_box(s.candidates.len()));
                us.push(t0.elapsed().as_micros());
                let (n1, b1) = alloc_snapshot();
                an += n1.saturating_sub(n0);
                ab += b1.saturating_sub(b0);
            }
        }
        print_stat(&summarize("backspace_nihao", us, an, ab));
    }

    // 5) 快速连打 + 退格混合（模拟连续快速输入时引擎线程队列逐键处理）
    {
        let seq = "nihaojintiantianqizhenhaowomenyiqichukuaiba";
        let mut us = Vec::with_capacity(rounds * seq.len() * 2);
        let mut an = 0u64;
        let mut ab = 0u64;
        for _ in 0..rounds {
            milaniem::engine::reset();
            for ch in seq.chars() {
                let key = ch.to_string();
                let (n0, b0) = alloc_snapshot();
                let t0 = Instant::now();
                let _ = milaniem::engine::push_key_snapshot_with(&key, |s| std::hint::black_box(s.candidates.len()));
                us.push(t0.elapsed().as_micros());
                let (n1, b1) = alloc_snapshot();
                an += n1.saturating_sub(n0);
                ab += b1.saturating_sub(b0);
            }
            for _ in 0..10 {
                let (n0, b0) = alloc_snapshot();
                let t0 = Instant::now();
                let _ = milaniem::engine::push_key_snapshot_with("backspace", |s| std::hint::black_box(s.candidates.len()));
                us.push(t0.elapsed().as_micros());
                let (n1, b1) = alloc_snapshot();
                an += n1.saturating_sub(n0);
                ab += b1.saturating_sub(b0);
            }
        }
        print_stat(&summarize("burst_type_backspace", us, an, ab));
    }

    // 6) 句模型/神经重排状态（证明默认开启、按键不阻塞）
    let (loaded, load_us) = milaniem::engine::sentence_model_status();
    let (sc_hits, sc_misses, sc_queued, sc_dropped, sc_calls, sc_scored, sc_promotions, sc_last_us) =
        milaniem::engine::sentence_cache_metrics();
    let (loaded_r, enabled_r, calls_r, scored_r, reranked_r, _, _, _, _, _) = milaniem::engine::rerank_diagnostics();
    println!("# state sentence_loaded={loaded} sentence_load_us={load_us} rerank_loaded={loaded_r} rerank_enabled={enabled_r} rerank_calls={calls_r} rerank_scored={scored_r} rerank_changed={reranked_r}");
    println!("# state sentence_cache hits={sc_hits} misses={sc_misses} queued={sc_queued} dropped={sc_dropped} infer_calls={sc_calls} scored={sc_scored} promotions={sc_promotions} last_infer_us={sc_last_us}");
    milaniem::engine::shutdown();
}
