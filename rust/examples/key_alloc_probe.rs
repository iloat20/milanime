use std::alloc::{GlobalAlloc, Layout, System};
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::Instant;
struct CountingAlloc;
static A: AtomicU64 = AtomicU64::new(0);
static B: AtomicU64 = AtomicU64::new(0);
static H: [AtomicU64; 24] = [const { AtomicU64::new(0) }; 24];
static HB: [AtomicU64; 24] = [const { AtomicU64::new(0) }; 24];
#[inline] fn bucket(n: usize) -> usize { if n == 0 { 0 } else { (usize::BITS - n.leading_zeros()) as usize } }
unsafe impl GlobalAlloc for CountingAlloc {
    unsafe fn alloc(&self, l: Layout) -> *mut u8 { A.fetch_add(1, Ordering::Relaxed); B.fetch_add(l.size() as u64, Ordering::Relaxed); let bk=bucket(l.size()); if bk<24 { H[bk].fetch_add(1, Ordering::Relaxed); HB[bk].fetch_add(l.size() as u64, Ordering::Relaxed); } unsafe { System.alloc(l) } }
    unsafe fn alloc_zeroed(&self, l: Layout) -> *mut u8 { A.fetch_add(1, Ordering::Relaxed); B.fetch_add(l.size() as u64, Ordering::Relaxed); let bk=bucket(l.size()); if bk<24 { H[bk].fetch_add(1, Ordering::Relaxed); HB[bk].fetch_add(l.size() as u64, Ordering::Relaxed); } unsafe { System.alloc_zeroed(l) } }
    unsafe fn realloc(&self, p: *mut u8, l: Layout, n: usize) -> *mut u8 { A.fetch_add(1, Ordering::Relaxed); B.fetch_add(n as u64, Ordering::Relaxed); let bk=bucket(n); if bk<24 { H[bk].fetch_add(1, Ordering::Relaxed); HB[bk].fetch_add(n as u64, Ordering::Relaxed); } unsafe { System.realloc(p, l, n) } }
    unsafe fn dealloc(&self, p: *mut u8, l: Layout) { unsafe { System.dealloc(p, l) } }
}
#[global_allocator] static G: CountingAlloc = CountingAlloc;
fn main() {
    let args: Vec<String> = std::env::args().collect();
    let dir = args.get(1).map(String::as_str).unwrap_or("/tmp/milanime99a/dict");
    let t0 = Instant::now();
    if !milanime::engine::init(dir) { eprintln!("init failed"); std::process::exit(1); }
    println!("# init_ms={} init_alloc={} init_bytes={}", t0.elapsed().as_millis(), A.load(Ordering::Relaxed), B.load(Ordering::Relaxed));
    for text in ["nihao", "zhonggou", "jintiantianqizhenhaowomenyiqichukuaiba", "d"] {
        for _ in 0..20 {
            for ch in text.chars() { let _ = milanime::engine::push_key_snapshot_with(&ch.to_string(), |s| s.candidates.len()); }
            milanime::engine::reset();
        }
        println!("# text={text}");
        for b in 0..24 { H[b].store(0, Ordering::Relaxed); HB[b].store(0, Ordering::Relaxed); }
        for ch in text.chars() {
            let (a0,b0)=(A.load(Ordering::Relaxed),B.load(Ordering::Relaxed));
            let t=Instant::now();
            let n=milanime::engine::push_key_snapshot_with(&ch.to_string(), |s| s.candidates.len());
            let us=t.elapsed().as_micros();
            println!("key={ch} cands={n} us={us} alloc={} bytes={}", A.load(Ordering::Relaxed)-a0, B.load(Ordering::Relaxed)-b0);
            let mut hb = String::new(); for b in 0..24 { let c=H[b].swap(0, Ordering::Relaxed); if c>0 { hb.push_str(&format!(" [2^{}={}c/{}B]", b, c, HB[b].swap(0, Ordering::Relaxed))); } }
            println!("  sizes:{hb}");
        }
        let (a0,b0)=(A.load(Ordering::Relaxed),B.load(Ordering::Relaxed));
        milanime::engine::reset();
        let (a1,b1)=(A.load(Ordering::Relaxed),B.load(Ordering::Relaxed));
        println!("reset alloc={} bytes={}", a1-a0, b1-b0);
    }
    milanime::engine::shutdown();
}
