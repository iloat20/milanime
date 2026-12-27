//! 导出离线重排训练数据：引擎候选列表（只读本地词典，不涉及用户输入）。
//! 用法：cargo run --release --example dump_rerank_data -- <dict_dir> <out_tsv> <max_keys> [keys_tsv...]
//! 默认按词典 `.qj` 高词频键抽取；也可传入 keys_tsv 从评测集收集真实输入做对照。
use std::fs::File;
use std::io::{BufWriter, Write};

fn collect_keys(dict_dir: &str, max_keys: usize) -> Vec<String> {
    // 运行时词典为青简 `.qj`（Dictionary v1）：按全库最高词频（由高到低）抽取 3~10 字母全拼键，
    // 复现旧版 sqlite 词表样本的选取口径；`msime-pinyin.db` 只是空壳 schema，不能再作为键来源。
    let path = std::path::Path::new(dict_dir).join("msime-pinyin.qj");
    let raw = match std::fs::read(&path) {
        Ok(raw) => raw,
        Err(e) => {
            eprintln!("read {} failed: {e}", path.display());
            return Vec::new();
        }
    };
    let u16_at = |off: usize| -> Option<u16> {
        raw.get(off..off + 2).map(|b| u16::from_le_bytes([b[0], b[1]]))
    };
    let u32_at = |off: usize| -> Option<u32> {
        raw.get(off..off + 4).map(|b| u32::from_le_bytes([b[0], b[1], b[2], b[3]]))
    };
    let u64_at = |off: usize| -> Option<u64> {
        raw.get(off..off + 8).map(|b| {
            u64::from_le_bytes([b[0], b[1], b[2], b[3], b[4], b[5], b[6], b[7]])
        })
    };
    if raw.len() < 32 || &raw[..8] != b"QINGJIAN" {
        eprintln!("invalid qj header: {}", path.display());
        return Vec::new();
    }
    let section_count = u32_at(12).unwrap_or(0) as usize;
    let mut keys_sec = None;
    let mut indx_sec = None;
    let mut slot_sec = None;
    for i in 0..section_count {
        let base = 32 + i * 24;
        let Some(off) = u64_at(base + 8) else { break };
        let Some(len) = u64_at(base + 16) else { break };
        let sec = (off as usize, len as usize);
        match &raw[base..base + 4] {
            b"KEYS" => keys_sec = Some(sec),
            b"INDX" => indx_sec = Some(sec),
            b"SLOT" => slot_sec = Some(sec),
            _ => {}
        }
    }
    let (Some((keys_off, keys_len)), Some((indx_off, indx_len)), Some((slot_off, slot_len))) =
        (keys_sec, indx_sec, slot_sec)
    else {
        eprintln!("qj missing KEYS/INDX/SLOT sections");
        return Vec::new();
    };
    if keys_off + keys_len > raw.len() || indx_off + indx_len > raw.len() || slot_off + slot_len > raw.len() {
        eprintln!("qj section out of bounds");
        return Vec::new();
    }
    let keys = &raw[keys_off..keys_off + keys_len];
    let mut ranked: Vec<(u32, String)> = Vec::new();
    let mut pos = indx_off;
    while pos + 16 <= indx_off + indx_len {
        let Some(kstart) = u32_at(pos) else { break };
        let Some(first_slot) = u32_at(pos + 4) else { break };
        let Some(key_len) = u16_at(pos + 12) else { break };
        pos += 16;
        let (ks, kl) = (kstart as usize, key_len as usize);
        let Some(key_bytes) = keys.get(ks..ks + kl) else { continue };
        let Ok(space_key) = std::str::from_utf8(key_bytes) else { continue };
        let key: String = space_key.chars().filter(|c| *c != ' ').collect();
        if key.len() < 3 || key.len() > 10 || !key.chars().all(|c| c.is_ascii_lowercase()) {
            continue;
        }
        let slot_at = slot_off + first_slot as usize * 12;
        let Some(freq) = u32_at(slot_at + 4) else { continue };
        ranked.push((freq, key));
    }
    ranked.sort_by(|a, b| b.0.cmp(&a.0).then_with(|| a.1.cmp(&b.1)));
    ranked.into_iter().take(max_keys).map(|(_, key)| key).collect()
}

fn collect_keys_from_files(files: &[String], max_keys: usize) -> Vec<String> {
    let mut set = std::collections::BTreeSet::new();
    for path in files {
        let raw = match std::fs::read_to_string(path) {
            Ok(raw) => raw,
            Err(e) => {
                eprintln!("skip keys file {path}: {e}");
                continue;
            }
        };
        for line in raw.lines() {
            let line = line.trim();
            if line.is_empty() || line.starts_with('#') {
                continue;
            }
            let fields: Vec<&str> = line.split('\t').collect();
            let as_key = |s: &str| -> Option<String> {
                if s.is_empty() || !s.chars().all(|c| c == '\'' || c.is_ascii_lowercase()) {
                    return None;
                }
                let k = s.replace('\'', "");
                (k.len() >= 3 && k.len() <= 40).then_some(k)
            };
            // 兼容两类评测集：第 2 列为 preedit（长句/产品快照集），或第 1 列为 input_key、第 2 列为中文期望（词库质量集）。
            let key = fields.get(1).and_then(|s| as_key(s))
                .or_else(|| fields.first().and_then(|s| as_key(s)));
            if let Some(key) = key {
                set.insert(key);
            }
        }
    }
    let mut v: Vec<String> = set.into_iter().collect();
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
    let key_files: Vec<String> = args.get(4..).map(|a| a.to_vec()).unwrap_or_default();
    let keys = if key_files.is_empty() {
        collect_keys(dict_dir, max_keys)
    } else {
        collect_keys_from_files(&key_files, max_keys)
    };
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
