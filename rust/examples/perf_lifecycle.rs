//! v0.9.99 生命周期/内存基准：init、模型加载、冷首键、预热后首键、RSS/HWM。
//! 用法：perf_lifecycle <fresh_dict_dir>
use std::alloc::{GlobalAlloc, Layout, System};
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::Instant;
struct CountingAlloc;
static A: AtomicU64 = AtomicU64::new(0);
static B: AtomicU64 = AtomicU64::new(0);
unsafe impl GlobalAlloc for CountingAlloc {
    unsafe fn alloc(&self, l: Layout) -> *mut u8 { A.fetch_add(1, Ordering::Relaxed); B.fetch_add(l.size() as u64, Ordering::Relaxed); unsafe { System.alloc(l) } }
    unsafe fn alloc_zeroed(&self, l: Layout) -> *mut u8 { A.fetch_add(1, Ordering::Relaxed); B.fetch_add(l.size() as u64, Ordering::Relaxed); unsafe { System.alloc_zeroed(l) } }
    unsafe fn realloc(&self, p: *mut u8, l: Layout, n: usize) -> *mut u8 { A.fetch_add(1, Ordering::Relaxed); B.fetch_add(n as u64, Ordering::Relaxed); unsafe { System.realloc(p, l, n) } }
    unsafe fn dealloc(&self, p: *mut u8, l: Layout) { unsafe { System.dealloc(p, l) } }
}
#[global_allocator] static G: CountingAlloc = CountingAlloc;
fn rss() -> (u64, u64) {
    let s = std::fs::read_to_string("/proc/self/status").unwrap_or_default();
    let mut rss = 0; let mut hwm = 0;
    for line in s.lines() {
        if let Some(v) = line.strip_prefix("VmRSS:") { rss = v.split_whitespace().next().and_then(|x| x.parse().ok()).unwrap_or(0); }
        if let Some(v) = line.strip_prefix("VmHWM:") { hwm = v.split_whitespace().next().and_then(|x| x.parse().ok()).unwrap_or(0); }
    }
    (rss, hwm)
}
fn main() {
    let dir = std::env::args().nth(1).unwrap_or_else(|| "/tmp/milaniem99life/dict".into());
    let first_key = std::env::args().nth(2).unwrap_or_else(|| "n".into());
    let (_r0,_h0)=rss();
    let (a0,b0)=(A.load(Ordering::Relaxed),B.load(Ordering::Relaxed));
    let t=Instant::now();
    if !milaniem::engine::init(&dir) { eprintln!("init failed"); std::process::exit(1); }
    let init_ms=t.elapsed().as_micros() as f64/1000.0;
    let (r1,h1)=rss();
    let (a1,b1)=(A.load(Ordering::Relaxed),B.load(Ordering::Relaxed));
    let (loaded, load_us)=milaniem::engine::sentence_model_status();
    println!("phase=init init_ms={init_ms:.1} alloc={} bytes={} rss_kb={r1} hwm_kb={h1} model_loaded={loaded} model_load_us={load_us}", a1-a0, b1-b0);
    // 首次输入（冷字典页/冷 SQLite 语句）：init 后不预热
    let (a2,b2)=(A.load(Ordering::Relaxed),B.load(Ordering::Relaxed));
    let t=Instant::now();
    let n=milaniem::engine::push_key_snapshot_with(&first_key, |s| s.candidates.len());
    let first_us=t.elapsed().as_micros();
    let (r2,h2)=rss();
    println!("phase=first_key key={first_key} cands={n} us={first_us} alloc={} bytes={} rss_kb={r2} hwm_kb={h2}", A.load(Ordering::Relaxed)-a2, B.load(Ordering::Relaxed)-b2);
    // 同一会话 reset 后再输入 n（暖首键）
    let t=Instant::now(); milaniem::engine::reset(); let reset_us=t.elapsed().as_micros();
    let (a3,b3)=(A.load(Ordering::Relaxed),B.load(Ordering::Relaxed));
    let t=Instant::now();
    let n2=milaniem::engine::push_key_snapshot_with(&first_key, |s| s.candidates.len());
    let warm_us=t.elapsed().as_micros();
    println!("phase=warm_first_key reset_us={reset_us} key={first_key} cands={n2} us={warm_us} alloc={} bytes={}", A.load(Ordering::Relaxed)-a3, B.load(Ordering::Relaxed)-b3);
    // 输入完整 nihao + 20 轮复位，观测常驻 RSS
    for _ in 0..20 {
        milaniem::engine::reset();
        for ch in "nihao".chars() { let _ = milaniem::engine::push_key_snapshot_with(&ch.to_string(), |s| s.candidates.len()); }
    }
    let (r3,h3)=rss();
    let t=Instant::now(); milaniem::engine::shutdown(); let shutdown_us=t.elapsed().as_micros();
    let (r4,h4)=rss();
    println!("phase=resident rss_kb={r3} hwm_kb={h3} after_shutdown_us={shutdown_us} rss_after_kb={r4} hwm_after_kb={h4}");
}
