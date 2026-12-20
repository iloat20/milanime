//! 批量调用产品同款 probe_corrections：读取 `engine_preedit<TAB>variants(空格分隔)`，输出 `engine_preedit<TAB>variant<TAB>words('|')`。
//! 用法：eval_probe_batch <dict_dir> <variants.tsv> <out.tsv>
fn main() {
    let args: Vec<String> = std::env::args().collect();
    let dict_dir = args.get(1).expect("dict_dir");
    let variants_path = args.get(2).expect("variants");
    let out_path = args.get(3).expect("out");
    let text = std::fs::read_to_string(variants_path).expect("read variants");
    if !milanime::engine::init(dict_dir) { eprintln!("init failed {dict_dir}"); std::process::exit(1); }
    let mut out = String::new();
    out.push_str("# engine_preedit\tvariant\twords('|')\n");
    for raw in text.lines() {
        let line = raw.trim();
        if line.is_empty() || line.starts_with('#') { continue; }
        let mut cols = line.split('\t');
        let preedit = cols.next().unwrap_or("");
        let variants = cols.next().unwrap_or("").trim();
        if variants.is_empty() { continue; }
        milanime::engine::reset();
        for ch in preedit.chars() {
            if ch == '\'' { continue; }
            let _ = milanime::engine::push_key_snapshot(&ch.to_string());
        }
        let res = milanime::engine::probe_corrections(variants);
        if res.len() > 1 {
            out.push_str(&format!("{}\t{}\t{}\n", preedit, res[0], res[1..].join("|")));
        }
    }
    std::fs::write(out_path, out).expect("write probes");
    milanime::engine::shutdown();
}
