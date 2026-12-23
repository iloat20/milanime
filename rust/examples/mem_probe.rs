//! 内存占用诊断探针：按真实输入序列连续组字/重置，观测 RSS 增长与缓存压力。
//! 用法：mem_probe <dict_dir> [distinct_inputs=400]
use std::time::Instant;

fn rss_kb() -> u64 {
    let Ok(s) = std::fs::read_to_string("/proc/self/status") else { return 0 };
    for line in s.lines() {
        if let Some(rest) = line.strip_prefix("VmRSS:") {
            return rest.split_whitespace().next().and_then(|v| v.parse().ok()).unwrap_or(0);
        }
    }
    0
}


fn dump_smaps(label: &str) {
    let Ok(s) = std::fs::read_to_string("/proc/self/smaps") else { return };
    let mut entries: Vec<(u64, u64, String)> = Vec::new();
    let mut current = String::new();
    let mut rss = 0u64;
    let mut priv_dirty = 0u64;
    let mut have = false;
    let flush = |entries: &mut Vec<(u64,u64,String)>, rss: u64, pd: u64, cur: &str| {
        if rss > 0 { entries.push((rss, pd, cur.to_string())); }
    };
    for line in s.lines() {
        let is_header = line.as_bytes().first().is_some_and(|b| b.is_ascii_hexdigit())
            && line.split_whitespace().next().is_some_and(|a| a.contains('-') && !a.contains(':') && a.len() >= 9);
        if is_header {
            if have { flush(&mut entries, rss, priv_dirty, &current); }
            current = line.to_string(); rss = 0; priv_dirty = 0; have = true; continue;
        }
        if let Some(r) = line.strip_prefix("Rss:") { rss = r.split_whitespace().next().and_then(|v| v.parse().ok()).unwrap_or(0); }
        else if let Some(r) = line.strip_prefix("Private_Dirty:") { priv_dirty = r.split_whitespace().next().and_then(|v| v.parse().ok()).unwrap_or(0); }
    }
    if have { flush(&mut entries, rss, priv_dirty, &current); }
    entries.sort_unstable_by(|a,b| b.0.cmp(&a.0));
    println!("--- {} top mappings: rss_kb priv_dirty_kb name ---", label);
    for (kb, pd, name) in entries.into_iter().take(16) {
        let short: String = name.chars().take(105).collect();
        println!("  {:>7} {:>7}  {}", kb, pd, short);
    }
}

fn main() {
    let args: Vec<String> = std::env::args().collect();
    let dict_dir = args.get(1).map(String::as_str).expect("dict_dir");
    let n: usize = args.get(2).and_then(|s| s.parse().ok()).unwrap_or(400);
    let t0 = Instant::now();
    let ok = milanime::engine::init(dict_dir);
    println!("init_ok={} init_ms={:.1} rss_kb={}", ok, t0.elapsed().as_secs_f64() * 1000.0, rss_kb());
    if !ok { std::process::exit(1); }
    // 真实混合：高频全拼、模糊音、长句、简拼与随机合法音节组合。
    let samples: Vec<&str> = vec![
        "nihao", "zhongguo", "weixin", "gongzuo", "jintian", "shijian", "wenti", "keyi",
        "zenme", "shenme", "xianzai", "mingtian", "pengyou", "shouji", "diannao", "yinhang",
        "gupiao", "jijin", "licai", "shouru", "zhichu", "yusuan", "baoxian", "fangdai",
        "lvyou", "feiji", "huoche", "jiudian", "canting", "kafei", "chaoshi", "yiyuan",
        "xuexiao", "laoshi", "xuesheng", "kaoshi", "chengji", "biye", "zhaopin", "mianshi",
        "gongzi", "fuli", "jiaban", "zhoumo", "xiaban", "shangban", "dengji", "kaoqin",
        "wode", "nide", "tade", "zhege", "nage", "shenme", "zenmeban", "weishenme",
        "zenmeyang", "duibudui", "haode", "xing", "keyima", "meiguanxi", "bukeyi", "zaijian",
        "xiexie", "duibuqi", "qingwen", "qingshu", "zhidao", "buzhidao", "keneng", "yiding",
        "yinggai", "xuyao", "xiangyao", "xihuan", "taoyan", "kaixin", "nanguo", "shengqi",
        "leile", "kunle", "ele", "haoe", "chifan", "shuijiao", "qichuang", "xiyipu",
        "dajia", "ziyou", "pingguo", "xiangjiao", "xigua", "putao", "juzi", "caomei",
        "shucai", "niunai", "mianbao", "jidan", "mifan", "miantiao", "baozi", "jiaozi",
        "huoguo", "shaokao", "malatang", "naicha", "kele", "kuangquanshui", "pijiu", "hongjiu",
    ];
    let warm_t0 = Instant::now();
    let mut typed = 0usize;
    let mut peak = rss_kb();
    let mut last = peak;
    for round in 0..n {
        let base = samples[round % samples.len()];
        // 用 round 派生不同字母串，覆盖大量不同前缀/切分/模糊路径，但保持可重复。
        let suffix = format!("{}{}", (b'a' + (round % 20) as u8) as char, (b'a' + ((round / 20) % 20) as u8) as char);
        let text = if round < samples.len() * 3 { format!("{}{}", base, suffix) } else { format!("{}{}{}", base, suffix, ((round / 400) % 9) as u8) };
        milanime::engine::reset();
        for ch in text.chars().take(12) {
            let _ = milanime::engine::push_key_snapshot(&ch.to_string());
            typed += 1;
        }
        if round % 50 == 49 {
            let now = rss_kb();
            if now > peak { peak = now; }
            println!("round={} typed={} rss_kb={} delta_kb={}", round + 1, typed, now, now as i64 - last as i64);
            last = now;
        }
    }
    println!("done typed={} warm_ms={} rss_kb={} peak_kb={}", typed, warm_t0.elapsed().as_millis(), rss_kb(), peak.max(rss_kb()));
    milanime::engine::trim_memory_caches();
    println!("trim_caches done rss_kb={}", rss_kb());
    dump_smaps("after_warm");
    milanime::engine::shutdown();
    dump_smaps("after_shutdown");
    return;
    milanime::engine::shutdown();
    println!("after_shutdown rss_kb={}", rss_kb());
}
