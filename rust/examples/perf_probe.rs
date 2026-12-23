//! P3-2/P3-3 轻量主机性能探针：冷启动 init 耗时、首键延迟、RSS/HWM、minflt、PrefixIndex(mmapped .idx) 驻留页。
//! 用法：perf_probe <dict_dir> [text=nihao] [rounds=300]
//! 仅输出进程级测量值，不读取/输出用户内容；无真机数据时作为 host 参考。
use std::time::Instant;

fn proc_status_kb(key: &str) -> u64 {
    let Ok(s) = std::fs::read_to_string("/proc/self/status") else { return 0 };
    for line in s.lines() {
        if let Some(rest) = line.strip_prefix(key) {
            return rest.split_whitespace().next().and_then(|v| v.parse().ok()).unwrap_or(0);
        }
    }
    0
}

fn proc_faults() -> (u64, u64) {
    let Ok(s) = std::fs::read_to_string("/proc/self/stat") else { return (0, 0) };
    let Some(pos) = s.rfind(')') else { return (0, 0) };
    let rest = s[pos + 1..].trim_start();
    let parts: Vec<&str> = rest.split_whitespace().collect();
    // comm 之后第 1 项是 state(field3)；minflt=field10 -> idx7, majflt=field12 -> idx9
    let min = parts.get(7).and_then(|v| v.parse().ok()).unwrap_or(0);
    let maj = parts.get(9).and_then(|v| v.parse().ok()).unwrap_or(0);
    (min, maj)
}

/// 解析 /proc/self/smaps 中指定文件映射的 Size/Rss/Shared_Clean/Private_Dirty（KB）。
fn smaps_for(suffix: &str) -> (u64, u64, u64) {
    let Ok(s) = std::fs::read_to_string("/proc/self/smaps") else { return (0, 0, 0) };
    let mut hit = false;
    let mut size = 0u64;
    let mut rss = 0u64;
    let mut shared = 0u64;
    for line in s.lines() {
        let is_header = line.as_bytes().first().is_some_and(|b| b.is_ascii_hexdigit())
            && line.split_whitespace().next().is_some_and(|a| a.contains('-') && a.contains(':') == false && a.len() >= 9);
        if is_header {
            hit = line.contains(suffix);
            continue;
        }
        if !hit { continue; }
        let val = |k: &str| line.strip_prefix(k).and_then(|r| r.split_whitespace().next()).and_then(|v| v.parse::<u64>().ok()).unwrap_or(0);
        if line.starts_with("Size:") { size += val("Size:"); }
        else if line.starts_with("Rss:") { rss += val("Rss:"); }
        else if line.starts_with("Shared_Clean:") { shared += val("Shared_Clean:"); }
    }
    (size, rss, shared)
}

fn pct(mut v: Vec<u128>, p: f64) -> u128 {
    if v.is_empty() { return 0; }
    v.sort_unstable();
    v[((v.len() - 1) as f64 * p).round() as usize]
}


/// 打印 smaps 中占用最高的匿名/文件映射，定位 RSS 来源（仅诊断，不参与产物）。
fn dump_top_mappings(label: &str, top_n: usize) {
    let Ok(s) = std::fs::read_to_string("/proc/self/smaps") else { return };
    let mut entries: Vec<(u64, String)> = Vec::new();
    let mut current = String::new();
    let mut rss = 0u64;
    let mut have = false;
    for line in s.lines() {
        let is_header = line.as_bytes().first().is_some_and(|b| b.is_ascii_hexdigit())
            && line.split_whitespace().next().is_some_and(|a| a.contains('-') && !a.contains(':') && a.len() >= 9);
        if is_header {
            if have && rss > 0 { entries.push((rss, current.clone())); }
            current = line.to_string();
            rss = 0;
            have = true;
            continue;
        }
        if let Some(rest) = line.strip_prefix("Rss:") {
            rss = rest.split_whitespace().next().and_then(|v| v.parse().ok()).unwrap_or(0);
        }
    }
    if have && rss > 0 { entries.push((rss, current)); }
    entries.sort_unstable_by(|a, b| b.0.cmp(&a.0));
    println!("--- {} top mappings (KB) ---", label);
    for (kb, name) in entries.into_iter().take(top_n) {
        println!("  {:>7} KB  {}", kb, if name.len() > 110 { &name[..110] } else { &name });
    }
}

fn main() {
    let args: Vec<String> = std::env::args().collect();
    let dict_dir = args.get(1).map(String::as_str).expect("dict_dir");
    let text = args.get(2).map(String::as_str).unwrap_or("nihao");
    let rounds: usize = args.get(3).and_then(|s| s.parse().ok()).unwrap_or(300);
    let (f0, _) = proc_faults();
    let t0 = Instant::now();
    let ok = milanime::engine::init(dict_dir);
    let init_ms = t0.elapsed().as_secs_f64() * 1000.0;
    let (f1, _) = proc_faults();
    let (idx_size, idx_rss, idx_shared) = smaps_for("msime-pinyin.idx");
    println!("init_ok={} init_ms={:.2} init_minflt={}", ok, init_ms, f1.saturating_sub(f0));
    println!("after_init rss_kb={} hwm_kb={} idx_size_kb={} idx_rss_kb={} idx_shared_clean_kb={}",
        proc_status_kb("VmRSS:"), proc_status_kb("VmHWM:"), idx_size, idx_rss, idx_shared);
    dump_top_mappings("after_init", 14);
    if !ok { std::process::exit(1); }
    // 首键：从空态按第一个字母，测量冷查询（含 index / sqlite 首次触页）
    milanime::engine::reset();
    let (k0f, _) = proc_faults();
    let kt0 = Instant::now();
    let first_key = text.chars().next().unwrap_or('n').to_string();
    let first_snap = milanime::engine::push_key_snapshot(&first_key);
    let first_us = kt0.elapsed().as_secs_f64() * 1_000_000.0;
    let (k1f, _) = proc_faults();
    let (idx_rss2, _, _) = smaps_for("msime-pinyin.idx");
    println!("first_key='{}' us={:.1} minflt={} cands={} idx_rss_kb={}", first_key, first_us, k1f.saturating_sub(k0f), first_snap.candidates.len(), idx_rss2);
    // 逐键 warm：每个 round 重新输入整串，统计每次 push_key_snapshot 的 μs
    let mut lat = Vec::with_capacity(rounds * text.len());
    for _ in 0..rounds {
        milanime::engine::reset();
        for ch in text.chars() {
            let ks = Instant::now();
            let _ = milanime::engine::push_key_snapshot(&ch.to_string());
            lat.push(ks.elapsed().as_nanos());
        }
    }
    let avg = lat.iter().sum::<u128>() as f64 / lat.len().max(1) as f64 / 1000.0;
    println!("warm text={} keys={} avg_us={:.1} p50_us={} p95_us={} p99_us={} max_us={}",
        text, text.len() * rounds, avg, pct(lat.clone(), 0.5) / 1000, pct(lat.clone(), 0.95) / 1000, pct(lat.clone(), 0.99) / 1000, pct(lat, 1.0) / 1000);
    let (idx_size3, idx_rss3, idx_shared3) = smaps_for("msime-pinyin.idx");
    println!("after_warm rss_kb={} hwm_kb={} idx_size_kb={} idx_rss_kb={} idx_shared_clean_kb={}",
        proc_status_kb("VmRSS:"), proc_status_kb("VmHWM:"), idx_size3, idx_rss3, idx_shared3);
    dump_top_mappings("after_warm", 14);
    milanime::engine::shutdown();
}
