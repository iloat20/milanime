//! 导出离线重排训练数据：引擎候选列表（只读本地词典，不涉及用户输入）。
//! 用法：cargo run --release --example dump_rerank_data -- <dict_dir> <out_tsv> <max_keys>
use std::fs::File;
use std::io::{BufWriter, Write};

fn collect_keys(dict_dir: &str, max_keys: usize) -> Vec<String> {
    let mut set = std::collections::BTreeSet::new();
    let db_path = std::path::Path::new(dict_dir).join("msime-pinyin.db");
    if let Ok(conn) = rusqlite::Connection::open(&db_path) {
        if let Ok(mut stmt) = conn.prepare("select name from sqlite_master where type='table' and name like 'tbl_1_%'") {
            if let Ok(names) = stmt.query_map([], |r| r.get::<_, String>(0)) {
                for name in names.flatten() {
                    let sql = format!(
                        "select key, max(weight) as w from {name} where length(key) between 3 and 10 group by key order by w desc limit 300"
                    );
                    if let Ok(mut q) = conn.prepare(&sql) {
                        if let Ok(rows) = q.query_map([], |r| r.get::<_, String>(0)) {
                            for k in rows.flatten() {
                                if k.chars().all(|c| c.is_ascii_lowercase()) {
                                    set.insert(k);
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    let mut v: Vec<String> = set.into_iter().collect();
    // 稳定抽样到 max_keys，覆盖各字母
    if v.len() > max_keys {
        let step = (v.len() as f64 / max_keys as f64).max(1.0);
        let mut picked = Vec::with_capacity(max_keys);
        let mut i = 0.0f64;
        while (i as usize) < v.len() && picked.len() < max_keys {
            picked.push(v[i as usize].clone());
            i += step;
        }
        v = picked;
    }
    v
}

fn main() {
    let args: Vec<String> = std::env::args().collect();
    let dict_dir = args.get(1).map(String::as_str).unwrap_or("/tmp/milanime-bench/files/dict");
    let out = args.get(2).map(String::as_str).unwrap_or("/tmp/rerank_data.tsv");
    let max_keys: usize = args.get(3).and_then(|s| s.parse().ok()).unwrap_or(600);
    if !milanime::engine::init(dict_dir) {
        eprintln!("engine init failed");
        std::process::exit(1);
    }
    let keys = collect_keys(dict_dir, max_keys);
    let mut w = BufWriter::new(File::create(out).expect("create out"));
    let mut written = 0usize;
    for key in &keys {
        milanime::engine::reset();
        let mut last = Vec::new();
        for ch in key.chars() {
            last = milanime::engine::push_key(&ch.to_string());
        }
        if last.len() >= 2 {
            writeln!(w, "{}\t{}", key, last.iter().take(6).map(|s| s.as_str()).collect::<Vec<_>>().join("\t")).ok();
            written += 1;
        }
        milanime::engine::reset();
    }
    eprintln!("keys_scanned={} keys_written={}", keys.len(), written);
    milanime::engine::shutdown();
}
