//! 离线输入准确率评估（仅开发机使用，不进入 APK）。
//! 用法: cargo run --release --example host_eval -- <dict_dir> [--frequency] [--english] [--first N] [--no-fuzzy] [--tag name]

use std::path::Path;
use msime_engine::{
    Command, DictionaryAccess, FrequencyAdjustmentMode, FrequencyAdjustmentOptions,
    FuzzyPinyinOptions, Session, SessionOptions, fuzzy_rule, prepare_runtime_paths_without_english,
    request_autocorrect_mask,
};

const FUZZY_RULES: u32 = fuzzy_rule::Z_ZH
    | fuzzy_rule::C_CH
    | fuzzy_rule::S_SH
    | fuzzy_rule::N_L
    | fuzzy_rule::AN_ANG
    | fuzzy_rule::EN_ENG
    | fuzzy_rule::IN_ING
    | fuzzy_rule::IAN_IANG
    | fuzzy_rule::UAN_UANG
    | fuzzy_rule::UN_ONG;

const CASES: &[(&str, &str)] = &[
    ("nihao", "你好"),
    ("zhongguo", "中国"),
    ("shijie", "世界"),
    ("pengyou", "朋友"),
    ("gongzuo", "工作"),
    ("shouji", "手机"),
    ("dianhua", "电话"),
    ("weixin", "微信"),
    ("xiexie", "谢谢"),
    ("zhichi", "支持"),
    ("jintian", "今天"),
    ("mingtian", "明天"),
    ("xingqi", "星期"),
    ("jintiantianqihenhao", "今天天气很好"),
    ("mingtiantianqizenmeyang", "明天天气怎么样"),
    ("woshizhongguoren", "我是中国人"),
    ("qingbangwokanyixia", "请帮我看一下"),
    ("woyaofasongwenjian", "我要发送文件"),
    ("zhegewentizenmejiejue", "这个问题怎么解决"),
    ("womenyiqiquchifan", "我们一起去吃饭"),
    ("nizaiganshenme", "你在干什么"),
    ("wobuzhidaogaizenmeban", "我不知道该怎么办"),
    ("jintianwanshangyoukongma", "今天晚上有空吗"),
    ("mingtianjian", "明天见"),
    ("zhognguo", "中国"),
    ("zhongguoo", "中国"),
    ("shijiee", "世界"),
    ("zg", "中国"),
    ("wsm", "为什么"),
    ("meeting", "meeting"),
    ("ok", "ok"),
    ("wifi", "WiFi"),
    ("hello", "hello"),
    ("python", "python"),
    ("pdf", "pdf"),
    ("iphone", "iPhone"),
    ("github", "GitHub"),
    ("email", "email"),
    ("ai", "AI"),
    ("woyaomeeting", "我要meeting"),
];

fn main() {
    let args: Vec<String> = std::env::args().collect();
    let dict_dir = args.get(1).expect("dict_dir").clone();
    let mut freq_mode = FrequencyAdjustmentMode::Disabled;
    let mut use_english = false;
    let mut first_rows: usize = 4;
    let mut use_fuzzy = true;
    let mut tag = "base".to_string();
    let mut probe: Option<String> = None;
    let mut learn = false;
    let mut i = 2;
    while i < args.len() {
        match args[i].as_str() {
            "--frequency" => freq_mode = FrequencyAdjustmentMode::Promote,
            "--pin" => freq_mode = FrequencyAdjustmentMode::Pin,
            "--linear" => freq_mode = FrequencyAdjustmentMode::Linear,
            "--english" => use_english = true,
            "--no-fuzzy" => use_fuzzy = false,
            "--first" => { i += 1; first_rows = args[i].parse().unwrap(); }
            "--tag" => { i += 1; tag = args[i].clone(); }
            "--probe" => { i += 1; probe = Some(args[i].clone()); }
            "--learn" => learn = true,
            other => panic!("unknown arg {other}"),
        }
        i += 1;
    }
    let work = std::env::temp_dir().join(format!("milanime_eval_{tag}"));
    let _ = std::fs::remove_dir_all(&work);
    let user = work.join("user");
    let cache = work.join("cache");
    let paths = prepare_runtime_paths_without_english(Path::new(&dict_dir), &user, &cache, &format!("eval_{tag}")).unwrap();
    let access = DictionaryAccess::try_session(&paths.user_data, &paths.dictionaries).unwrap().unwrap();
    let mut options = SessionOptions::new(paths);
    options.learning = true;
    options.fuzzy_pinyin = FuzzyPinyinOptions { rules: if use_fuzzy { FUZZY_RULES } else { 0 } };
    options.autocorrect_types = request_autocorrect_mask(true, true);
    options.personal_context = true;
    options.quick_phrase_candidates = true;
    options.first_page_rows = first_rows;
    options.next_word_prediction = true;
    if !matches!(freq_mode, FrequencyAdjustmentMode::Disabled) {
        options.frequency = FrequencyAdjustmentOptions {
            mode: freq_mode,
            trigger_count: 1,
            linear_step: 5,
        };
    }
    if use_english {
        options.mixed_candidates = true;
        options.english.mixed_candidates = true;
    }
    let mut session = Session::new(options).unwrap();
    if learn {
        // 选中第二候选后取消，重新输入同一串，观察非首候选是否被个人词频提升到首位
        for b in "nihao".bytes() { session.character(b, false); }
        let before: Vec<String> = session.display_snapshot().candidates.iter().take(5).map(|c| c.word.to_string()).collect();
        let picked = session.select(4).commit.unwrap_or_default();
        session.command(Command::Cancel);
        for b in "nihao".bytes() { session.character(b, false); }
        let after: Vec<String> = session.display_snapshot().candidates.iter().take(5).map(|c| c.word.to_string()).collect();
        println!("[learn] before={before:?} picked={picked:?} after={after:?}");
        return;
    }
    if let Some(p) = probe {
        session.command(Command::Cancel);
        for b in p.bytes() { session.character(b, false); }
        let snap = session.display_snapshot();
        let words: Vec<String> = snap.candidates.iter().take(30).map(|c| c.word.to_string()).collect();
        println!("[probe {p}] {:?}", &words[..words.len().min(15)]);
        return;
    }
    let mut top1 = 0;
    let mut top5 = 0;
    let mut misses = Vec::new();
    for (input, expected) in CASES {
        session.command(Command::Cancel);
        for b in input.bytes() {
            session.character(b, false);
        }
        let snap = session.display_snapshot();
        let words: Vec<String> = snap.candidates.iter().take(30).map(|c| c.word.to_string()).collect();
        let p1 = words.first().map(String::as_str) == Some(*expected);
        let p5 = words.iter().take(5).any(|w| w == expected);
        if p1 { top1 += 1; }
        if p5 { top5 += 1; } else { misses.push(format!("{input}→{expected} got={:?}", &words[..words.len().min(5)])); }
        if !p1 {
            println!("  [not top1] {input} exp={expected} top5={:?}", &words[..words.len().min(5)]);
        }
    }
    println!("[{tag}] top1={top1}/{} top5={top5}/{}", CASES.len(), CASES.len());
    if !misses.is_empty() {
        println!("  misses:");
        for m in &misses { println!("   {m}"); }
    }
    drop(session);
    drop(access);
}
