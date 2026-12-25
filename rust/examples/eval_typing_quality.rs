//! 真实失败案例评测：一次生成产品层评测所需快照，并单独统计联想数量。
//! 用法：eval_typing_quality <dict_dir> <dataset.tsv> <snapshots_out.tsv> <predictions_out.tsv>
//! 快照输出列与 eval_snapshots 相同：category \t input \t engine_preedit \t candidates('|') \t sources(0..9)
//! 联想输出列：input \t expected \t committed \t candidate_index \t prediction_count \t prediction_flag
use std::env;

fn main() {
    let args: Vec<String> = env::args().collect();
    let dict_dir = args.get(1).expect("dict_dir");
    let dataset = args.get(2).expect("dataset");
    let snap_out = args.get(3).expect("snapshots_out");
    let pred_out = args.get(4).expect("predictions_out");
    let text = std::fs::read_to_string(dataset).expect("read dataset");
    if !milanime::engine::init(dict_dir) {
        eprintln!("init failed {dict_dir}");
        std::process::exit(1);
    }
    let mut snaps = String::new();
    snaps.push_str("# category\tinput\tengine_preedit\tcandidates('|')\tsources(0..9 per candidate)\n");
    let mut preds = String::new();
    preds.push_str("# input\texpected\tcommitted\tcandidate_index\tprediction_count\tprediction_flag\n");
    for raw in text.lines() {
        let line = raw.trim();
        if line.is_empty() || line.starts_with('#') {
            continue;
        }
        let cols: Vec<&str> = line.split('\t').collect();
        if cols.len() < 3 {
            continue;
        }
        let (category, input, expected) = (cols[0], cols[1], cols[2]);
        milanime::engine::reset();
        let mut snap = milanime::engine::UiSnapshot::default();
        for ch in input.chars() {
            if ch == '\'' {
                continue;
            }
            snap = milanime::engine::push_key_snapshot(&ch.to_string());
        }
        if snap.preedit.is_empty() && snap.candidates.is_empty() {
            snap = milanime::engine::snapshot();
        }
        // 与 Android 产品路径对齐：非法拼音/笔误输入在后台异步探测纠错词，再按当前 preedit
        // 同步给 Rust 并刷新快照；此前评测只按未合并纠错态统计，会低估 category=correction。
        if !snap.preedit.is_empty() {
            let arr = milanime::engine::probe_auto_correction("");
            if arr.len() > 1 {
                let preedit = snap.preedit.clone();
                milanime::engine::set_correction_words(preedit, arr[1..].to_vec());
                snap = milanime::engine::snapshot();
            }
        }
        let sources: String = (0..snap.candidates.len())
            .map(|i| char::from(b'0' + snap.sources.get(i).copied().unwrap_or(0).min(9)))
            .collect();
        snaps.push_str(&format!(
            "{}\t{}\t{}\t{}\t{}\n",
            category,
            input,
            snap.preedit,
            snap.candidates.join("|"),
            sources
        ));
        if category == "prediction" {
            let want = expected.split('|').next().unwrap_or("");
            let idx = snap.candidates.iter().position(|w| w == want);
            if let Some(i) = idx {
                let (committed, after) = milanime::engine::select_snapshot(i);
                let count = after.candidates.len();
                preds.push_str(&format!(
                    "{}\t{}\t{}\t{}\t{}\t{}\n",
                    input, expected, committed, i, count, after.prediction
                ));
            } else {
                preds.push_str(&format!("{}\t{}\t\t-1\t0\tfalse\n", input, expected));
            }
        }
    }
    std::fs::write(snap_out, snaps).expect("write snapshots");
    std::fs::write(pred_out, preds).expect("write predictions");
    milanime::engine::shutdown();
}