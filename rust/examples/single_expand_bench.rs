//! v0.9.95 单字母展开缓存复测：重复快照 / reset 重开 / 选词 commit 重开。
//! 用法：single_expand_bench <dict_dir> <letter> <rounds>
use std::time::Instant;

fn pct(v: &mut [u128], p: f64) -> u128 {
    if v.is_empty() { return 0; }
    v.sort_unstable();
    v[((v.len() - 1) as f64 * p).round() as usize]
}

fn report(name: &str, mut us: Vec<u128>, expect: usize) {
    let p50 = pct(&mut us, 0.5); let p95 = pct(&mut us, 0.95); let max = *us.last().unwrap_or(&0);
    println!("{name}: n={} p50={p50}us p95={p95}us max={max}us expect_candidates={expect}", us.len());
}

fn main() {
    let args: Vec<String> = std::env::args().collect();
    let dict = args.get(1).expect("dict_dir");
    let key = args.get(2).cloned().unwrap_or_else(|| "d".into());
    let rounds: usize = args.get(3).and_then(|s| s.parse().ok()).unwrap_or(200);
    assert!(milanime::engine::init(dict), "init failed");
    // 预热一次完整展开
    let _ = milanime::engine::push_key_snapshot(&key);
    milanime::engine::reset();

    // 1) 同一单字母状态重复取快照（tracking 命中，不重复调用 expand_initial_candidates）
    let first = milanime::engine::push_key_snapshot(&key);
    assert_eq!(first.candidates.len(), 40);
    let mut repeat = Vec::with_capacity(rounds);
    for _ in 0..rounds {
        let t = Instant::now();
        let s = milanime::engine::snapshot();
        repeat.push(t.elapsed().as_micros());
        assert_eq!(s.candidates.len(), 40);
    }
    report("same_state_snapshot", repeat, 40);
    milanime::engine::reset();

    // 2) Cancel/reset 后重新打开同一单字母（走 expanded_initial_cache 行缓存）
    let mut reopen = Vec::with_capacity(rounds);
    let mut last = Vec::new();
    for _ in 0..rounds {
        milanime::engine::reset();
        let t = Instant::now();
        let s = milanime::engine::push_key_snapshot(&key);
        reopen.push(t.elapsed().as_micros());
        assert_eq!(s.candidates.len(), 40);
        last = s.candidates;
    }
    report("reset_reopen", reopen, 40);

    // 3) 真实选词上屏（commit 会 reset 词典行缓存）后再打同一单字母：expanded_initial_cache 仍命中
    milanime::engine::reset();
    let _ = milanime::engine::select(0);
    let mut recommit = Vec::with_capacity(rounds);
    for _ in 0..rounds {
        let t = Instant::now();
        let s = milanime::engine::push_key_snapshot(&key);
        recommit.push(t.elapsed().as_micros());
        assert_eq!(s.candidates.len(), 40);
        assert_eq!(s.candidates, last);
        let _ = milanime::engine::select(0);
    }
    report("commit_reopen", recommit, 40);
    milanime::engine::shutdown();
}
