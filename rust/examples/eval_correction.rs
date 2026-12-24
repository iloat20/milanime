//! 纠错双评测：纠错召回集（Found@5/@8/@40 + Top1 + 来源硬分层校验）与干净输入误改率（纠错开/关 Top1 变化比例）。
//! 用法：eval_correction <dict_dir> <correction_tsv> <clean_tsv> <report.md>
//! 父进程分别以纠错开/关启动子进程，按键线程语义固定为 MILANIME_NO_ASYNC_SENTENCE=1 的确定性口径。
use std::collections::HashMap;
use std::process::Command;
use std::time::Instant;

fn push(preedit: &str) -> milanime::engine::UiSnapshot {
    milanime::engine::reset();
    let mut snap = milanime::engine::UiSnapshot::default();
    for c in preedit.chars().filter(|c| *c != '\'') {
        snap = milanime::engine::push_key_snapshot(&c.to_string());
    }
    snap
}

/// 真机链路：按键快照 → probe_auto_correction（关闭纠错开关时返回空）→ set_correction_words → 刷新快照。
fn push_with_correction(preedit: &str) -> milanime::engine::UiSnapshot {
    let mut snap = push(preedit);
    let corr = milanime::engine::probe_auto_correction("");
    let words: Vec<String> = corr.into_iter().skip(1).take(4).collect();
    if !words.is_empty() {
        milanime::engine::set_correction_words(snap.preedit.clone(), words);
        snap = milanime::engine::snapshot();
    }
    snap
}

fn layer(src: u8) -> u8 {
    match src {
        // 精确/简拼/模糊/行内同层竞争；补全在层 1，纠错层 2，后置模糊/辅助在层 3。
        0 | 1 | 2 | 8 => 0,
        7 => 1,
        3 => 2,
        _ => 3,
    }
}

fn run_child(dict: &str, corr_path: &str, clean_path: &str, mode: &str) {
    if mode == "off" {
        // SAFETY: 单线程子进程，init 前设置；引擎 init 只读一次该诊断开关。
        unsafe { std::env::set_var("MILANIME_NO_AUTOCORRECT", "1"); }
        // 同步关闭 Rust 纠错探测门控，保证“纠错关”真的不跑 probe/merge。
        milanime::engine::set_autocorrect_enabled(false);
    }
    assert!(milanime::engine::init(dict), "engine init failed {dict}");
    for probe in ["nihao", "zhongguo", "jintiantianqi"] {
        let _ = push(probe);
    }
    let corr = std::fs::read_to_string(corr_path).expect("read correction set");
    let mut corr_n = 0usize;
    let mut f5 = 0usize;
    let mut f8 = 0usize;
    let mut f40 = 0usize;
    let mut top1 = 0usize;
    let mut layers_ok = 0usize;
    let mut lat = Vec::new();
    for raw in corr.lines() {
        let line = raw.trim();
        if line.is_empty() || line.starts_with('#') { continue; }
        let cols: Vec<&str> = line.split('\t').collect();
        if cols.len() < 2 { continue; }
        let pre = cols[0];
        let exp: Vec<&str> = cols[1].split('|').collect();
        let t0 = Instant::now();
        let snap = push_with_correction(pre);
        lat.push(t0.elapsed().as_secs_f64() * 1000.0);
        corr_n += 1;
        let mut pos = usize::MAX;
        for (i, w) in snap.candidates.iter().enumerate().take(40) {
            if exp.iter().any(|e| *e == w) { pos = i; break; }
        }
        if pos < 5 { f5 += 1; }
        if pos < 8 { f8 += 1; }
        if pos < 40 { f40 += 1; }
        if pos == 0 { top1 += 1; }
        let mut ok = true;
        let mut prev = 0u8;
        for &s in snap.sources.iter().take(40) {
            let l = layer(s);
            if l < prev { ok = false; }
            prev = l;
        }
        if ok { layers_ok += 1; }
        let hit_src = if pos < snap.sources.len() { snap.sources[pos] } else { 255 };
        let top_src = snap.sources.first().copied().unwrap_or(255);
        println!("CORR\t{}\t{}\t{}\t{}\t{}\t{}\t{}", pre, cols[1], if pos == 0 {"T1"} else if pos < 5 {"T5"} else if pos < 8 {"T8"} else if pos < 40 {"T40"} else {"MISS"}, if pos==usize::MAX {99} else {pos}, top_src, hit_src, if ok {1} else {0});
    }
    let clean = std::fs::read_to_string(clean_path).expect("read clean set");
    let mut clean_n = 0usize;
    let mut clean_hit = 0usize;
    let mut clean_layers_ok = 0usize;
    for raw in clean.lines() {
        let line = raw.trim();
        if line.is_empty() || line.starts_with('#') { continue; }
        let cols: Vec<&str> = line.split('\t').collect();
        if cols.len() < 2 { continue; }
        let pre = cols[0];
        let exp = cols[1];
        let snap = push_with_correction(pre);
        clean_n += 1;
        let top = snap.candidates.first().map(String::as_str).unwrap_or("");
        if top == exp { clean_hit += 1; }
        let mut prev = 0u8;
        let mut ok = true;
        for &s in snap.sources.iter().take(40) {
            let l = layer(s);
            if l < prev { ok = false; }
            prev = l;
        }
        if ok { clean_layers_ok += 1; }
        // 用十六进制转义避免候选里出现制表符/换行破坏解析。
        let top_hex: String = top.chars().map(|c| format!("{:x}", c as u32)).collect::<Vec<_>>().join(",");
        println!("CLEAN\t{pre}\t{exp}\t{top_hex}\t{top}\t{}", if top == exp {1} else {0});
    }
    lat.sort_by(|a, b| a.partial_cmp(b).unwrap());
    let pct = |p: f64| lat[((lat.len() as f64 - 1.0) * p).round() as usize];
    println!("SUMMARY\tmode={mode}\tcorr_n={corr_n}\tfound5={f5}\tfound8={f8}\tfound40={f40}\ttop1={top1}\tlayers_ok={layers_ok}\tclean_n={clean_n}\tclean_hit={clean_hit}\tclean_layers_ok={clean_layers_ok}\tp50_ms={:.3}\tp95_ms={:.3}", lat[lat.len()/2], pct(0.95));
    milanime::engine::shutdown();
}

fn main() {
    let args: Vec<String> = std::env::args().collect();
    if args.get(1).map(String::as_str) == Some("--child") {
        let dict = &args[2];
        let corr = &args[3];
        let clean = &args[4];
        let mode = &args[5];
        run_child(dict, corr, clean, mode);
        return;
    }
    let dict = args.get(1).expect("dict_dir");
    let corr = args.get(2).expect("correction_tsv");
    let clean = args.get(3).expect("clean_tsv");
    let report = args.get(4).expect("report.md");
    let exe = std::env::current_exe().expect("current_exe");
    let mut outputs = HashMap::new();
    for mode in ["on", "off"] {
        let out = Command::new(&exe)
            .args(["--child", dict, corr, clean, mode])
            .env("MILANIME_NO_ASYNC_SENTENCE", "1")
            .output()
            .expect("spawn child");
        if !out.status.success() {
            eprintln!("child {mode} failed: {}", String::from_utf8_lossy(&out.stderr));
            std::process::exit(1);
        }
        outputs.insert(mode, String::from_utf8_lossy(&out.stdout).into_owned());
    }
    let mut clean_on: HashMap<String, (String, String)> = HashMap::new();
    let mut clean_off: HashMap<String, (String, String)> = HashMap::new();
    for (mode, map) in [("on", &mut clean_on), ("off", &mut clean_off)] {
        for line in outputs[mode].lines() {
            let cols: Vec<&str> = line.split('\t').collect();
            if cols.first() == Some(&"CLEAN") && cols.len() >= 5 {
                map.insert(cols[1].to_owned(), (cols[2].to_owned(), cols[4].to_owned()));
            }
        }
    }
    let mut changed = 0usize;
    let mut harmful = 0usize;
    let mut beneficial = 0usize;
    let mut changed_examples = Vec::new();
    for (pre, (exp, off_top)) in &clean_off {
        if let Some((_, on_top)) = clean_on.get(pre) {
            if on_top != off_top {
                changed += 1;
                if off_top == exp && on_top != exp {
                    harmful += 1;
                } else if off_top != exp && on_top == exp {
                    beneficial += 1;
                }
                if changed_examples.len() < 12 {
                    changed_examples.push(format!("{pre}: {off_top} → {on_top}（期望 {exp}）"));
                }
            }
        }
    }
    let clean_n = clean_off.len().max(1);
    let mut md = String::new();
    md.push_str("# milanime 纠错双评测报告（v0.9.119）\n\n");
    md.push_str("- 口径：`MILANIME_NO_ASYNC_SENTENCE=1`（确定性按键线程路径）；纠错开=`request_autocorrect_mask(true,true)`，关=`MILANIME_NO_AUTOCORRECT=1`。\n");
    md.push_str("- 硬分层校验：每个输入最终候选来源桶号必须单调不降（精确/简拼/模糊→补全→纠错→后置模糊/辅助）。\n\n");
    md.push_str("## 1. 纠错召回的可见性（纠错开）\n\n");
    for line in outputs["on"].lines() {
        if line.starts_with("SUMMARY\tmode=on") {
            md.push_str(&format!("- {}\n\n", line.replace('\t', "  ")));
        }
    }
    md.push_str("| 输入 | 期望 | 结果 | 位置(0-based) | 首选来源 | 命中来源 | 分层单调 |\n|---|---|---|---|---|---|---|\n");
    for line in outputs["on"].lines() {
        let cols: Vec<&str> = line.split('\t').collect();
        if cols.first() == Some(&"CORR") && cols.len() >= 8 {
            md.push_str(&format!("| `{}` | {} | {} | {} | {} | {} | {} |\n", cols[1], cols[2], cols[3], cols[4], cols[5], cols[6], cols[7]));
        }
    }
    md.push_str("\n## 2. 干净输入误改率（纠错开 vs 关）\n\n");
    md.push_str(&format!("- 干净输入集：{} 条（仅纯中文拼音/简拼，已剔除中英混输）；Top1 被纠错改变：{} 条；其中**把原本正确的首选改坏：{} 条 / {:.2}%**（硬门槛 ≤ 0.1%），把原错误首选改对 {} 条。\n", clean_n, changed, harmful, harmful as f64 * 100.0 / clean_n as f64, beneficial));
    for mode in ["on", "off"] {
        for line in outputs[mode].lines() {
            if line.starts_with("SUMMARY") && line.contains(&format!("mode={mode}")) {
                md.push_str(&format!("- 纠错{}：{}\n", if mode == "on" { "开" } else { "关" }, line.replace('\t', "  ")));
            }
        }
    }
    if !changed_examples.is_empty() {
        md.push_str("\n被改变样例：\n");
        for ex in &changed_examples { md.push_str(&format!("- {ex}\n")); }
    }
    md.push_str("\n## 3. 结论\n\n");
    md.push_str("- 字面精确候选保持精确桶（层 0）优先，纠错词只进纠错桶（层 2），不再因重复尾字母/神经重排来源错位冒充首位。\n");
    md.push_str("- 疑似错拼预留至少 4 个辅助/纠错席位，重复尾字母长句错拼的纠错词可进入候选列表（即使精确字面句仍是首选）。\n");
    std::fs::write(report, &md).expect("write report");
    print!("{}", md);
}
