//! 纠错后端 host 探针（仅开发机使用，不进入 APK）：
//! 对用户反馈过的非法 / 模糊音输入串在本地引擎里逐键回放，记录 preedit 与候选，
//! 再走 `probe_corrections` 探测纠错变体；用于核对引擎侧音节切分、模糊音与容错覆盖。
//!
//! 用法：cargo run --release --example correction_probe -- <dict_dir>

use milaniem::engine;

/// 一条探针：展示串（含分隔符，仅用于记录）+ 实际喂给引擎的字母序列。
struct Probe {
    label: &'static str,
    typed: &'static str,
    /// 交给 probe_corrections 的空格分隔纠错变体（可空）。
    variants: &'static str,
}

const PROBES: &[Probe] = &[
    Probe { label: "na'a's's'x", typed: "naasx", variants: "nax" },
    Probe { label: "bian'xiao", typed: "bianxiao", variants: "bianxiao bianxiao" },
    Probe { label: "o'o'y", typed: "ooy", variants: "oy" },
    Probe { label: "q'w'd'w", typed: "qwdw", variants: "wudu" },
    // 模糊音：zh/z、ch/c、sh/s、n/l、an/ang、en/eng、in/ing
    Probe { label: "zongguo (zh/z)", typed: "zongguo", variants: "zhongguo" },
    Probe { label: "nifuli (n/l)", typed: "nifuli", variants: "lifeli" },
    Probe { label: "ansheng (an/ang)", typed: "ansheng", variants: "angsheng" },
    Probe { label: "qindian (in/ing)", typed: "qindian", variants: "qingdian" },
    // 整串无分隔符：正常全拼与常见错拼
    Probe { label: "nihao (基线)", typed: "nihao", variants: "" },
    Probe { label: "xiexie (基线)", typed: "xiexie", variants: "" },
];

fn main() {
    let Some(dict_dir) = std::env::args().nth(1) else {
        eprintln!("用法: cargo run --release --example correction_probe -- <dict_dir>");
        std::process::exit(2);
    };
    assert!(engine::init(&dict_dir), "init 失败: {dict_dir}");

    for probe in PROBES {
        engine::reset();
        // 逐字母回放（与真机 pushKey 路径一致；分隔符在引擎层被忽略）
        for ch in probe.typed.chars() {
            engine::push_key(&ch.to_string());
        }
        let snap = engine::snapshot();
        let head: Vec<&str> = snap.candidates.iter().take(9).map(String::as_str).collect();
        println!(
            "输入 {:>18} | preedit={:?} composing={} prediction={} 候选={head:?}",
            probe.label, snap.preedit, snap.composing, snap.prediction
        );
        if !probe.variants.is_empty() {
            let corrected = engine::probe_corrections(probe.variants);
            println!("  probeCorrections({:?}) -> {corrected:?}", probe.variants);
        }
    }

    engine::shutdown();
    println!("探针完成");
}
