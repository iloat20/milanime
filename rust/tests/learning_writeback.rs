//! 学习写回语义：上屏计数、持久化、退格删光重打撤销、私密输入静音写入但保留读取排序。
use std::path::{Path, PathBuf};

static TEST_SERIAL: std::sync::Mutex<()> = std::sync::Mutex::new(());
fn lock_engine() -> std::sync::MutexGuard<'static, ()> {
    TEST_SERIAL.lock().unwrap_or_else(|e| e.into_inner())
}

fn setup_dict(tag: &str) -> (PathBuf, PathBuf) {
    let src = Path::new(env!("CARGO_MANIFEST_DIR")).join("../app/src/main/assets/dict");
    let work = std::env::temp_dir().join(format!("milanime-learn-{}-{}-{}", tag, std::process::id(), std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).unwrap().as_nanos()));
    let _ = std::fs::remove_dir_all(&work);
    let dict = work.join("dict");
    std::fs::create_dir_all(&dict).unwrap();
    for entry in std::fs::read_dir(&src).unwrap() {
        let entry = entry.unwrap();
        if !entry.file_type().unwrap().is_file() { continue; }
        let name = entry.file_name().to_string_lossy().to_string();
        if name.ends_with(".db") || name.ends_with(".qj") || name.ends_with(".bin") || name.ends_with(".safetensors") {
            std::fs::copy(entry.path(), dict.join(&name)).unwrap();
        }
    }
    (work, dict)
}

fn type_snapshot(text: &str) -> milanime::engine::UiSnapshot {
    let mut snap = milanime::engine::UiSnapshot::default();
    for ch in text.chars() {
        snap = milanime::engine::push_key_snapshot(&ch.to_string());
    }
    snap
}

fn select_word(text: &str, word: &str) -> milanime::engine::UiSnapshot {
    let snap = type_snapshot(text);
    let idx = snap.candidates.iter().position(|w| w == word)
        .unwrap_or_else(|| panic!("候选里找不到 {word}: {:?}", snap.candidates));
    let (selected, after) = milanime::engine::select_snapshot(idx);
    assert_eq!(selected, word, "应上屏 {word}");
    after
}

#[test]
fn usage_learning_persists_and_promotes_on_next_input() {
    let _guard = lock_engine();
    let (work, dict) = setup_dict("persist");
    let dir = dict.to_str().unwrap();
    assert!(milanime::engine::init(dir));
    milanime::engine::reset();
    let first = type_snapshot("da'yu");
    assert_eq!(first.candidates.first().map(String::as_str), Some("大于"));
    milanime::engine::reset();
    // 大雨(917) 与 大鱼(931) 同量级：一次选择可上浮到同量级组首位，但不得越过 12 倍高频的 大于。
    select_word("da'yu", "大雨");
    assert_eq!(milanime::engine::learned_usage_count("da'yu", "大雨"), 1);
    assert_eq!(milanime::engine::learned_usage_count("dayu", "大雨"), 1, "撇号/连写应归一为同一上下文");

    // 同一进程重新输入：累计次数立即参与排序（高频首位保护仍生效）。
    milanime::engine::reset();
    let again = type_snapshot("da'yu");
    assert_eq!(again.candidates.first().map(String::as_str), Some("大于"), "高频首位不得被低频词覆盖: {:?}", again.candidates);
    assert_eq!(again.candidates.get(1).map(String::as_str), Some("大雨"), "学过的同量级词应上浮到同量级组首位: {:?}", again.candidates);

    // 完整退出再 init：WAL 持久化后计数与同量级上浮仍保留。
    milanime::engine::shutdown();
    assert!(milanime::engine::init(dir));
    assert_eq!(milanime::engine::learned_usage_count("da'yu", "大雨"), 1);
    milanime::engine::reset();
    let reloaded = type_snapshot("da'yu");
    assert_eq!(reloaded.candidates.first().map(String::as_str), Some("大于"), "重启后高频首位保持: {:?}", reloaded.candidates);
    assert_eq!(reloaded.candidates.get(1).map(String::as_str), Some("大雨"), "重启后学习排序应保留: {:?}", reloaded.candidates);
    milanime::engine::shutdown();
    let _ = std::fs::remove_dir_all(work);
}

#[test]
fn backspace_retraction_undoes_previous_learning_when_retyping_different_word() {
    let _guard = lock_engine();
    let (work, dict) = setup_dict("retract");
    let dir = dict.to_str().unwrap();
    assert!(milanime::engine::init(dir));
    milanime::engine::reset();
    select_word("da'yu", "大鱼");
    assert_eq!(milanime::engine::learned_usage_count("da'yu", "大鱼"), 1);

    // 模拟输入框里把刚上屏的「大鱼」两个字都退格删掉，再重打同一段拼音改选「大于」。
    milanime::engine::note_backspace();
    milanime::engine::note_backspace();
    let _ = select_word("da'yu", "大于");
    assert_eq!(milanime::engine::learned_usage_count("da'yu", "大鱼"), 0, "换词后应撤销上一次学习");
    assert_eq!(milanime::engine::learned_usage_count("da'yu", "大于"), 1, "新词应正常学习");

    // 持久化后旧词计数也已删除，原排序恢复。
    milanime::engine::shutdown();
    assert!(milanime::engine::init(dir));
    assert_eq!(milanime::engine::learned_usage_count("da'yu", "大鱼"), 0);
    milanime::engine::reset();
    let snap = type_snapshot("da'yu");
    assert_eq!(snap.candidates.first().map(String::as_str), Some("大于"), "撤销后不应再置前: {:?}", snap.candidates);
    milanime::engine::shutdown();
    let _ = std::fs::remove_dir_all(work);
}

#[test]
fn backspace_retraction_does_not_double_count_same_word() {
    let _guard = lock_engine();
    let (work, dict) = setup_dict("same-word");
    assert!(milanime::engine::init(dict.to_str().unwrap()));
    milanime::engine::reset();
    select_word("da'yu", "大鱼");
    assert_eq!(milanime::engine::learned_usage_count("da'yu", "大鱼"), 1);
    milanime::engine::note_backspace();
    milanime::engine::note_backspace();
    let _ = select_word("da'yu", "大鱼");
    assert_eq!(milanime::engine::learned_usage_count("da'yu", "大鱼"), 1, "删光重打同一个词不应重复计数");
    milanime::engine::shutdown();
    let _ = std::fs::remove_dir_all(work);
}

#[test]
fn private_input_mutes_writes_but_keeps_learning_order() {
    let _guard = lock_engine();
    let (work, dict) = setup_dict("private");
    let dir = dict.to_str().unwrap();
    assert!(milanime::engine::init(dir));
    milanime::engine::reset();
    select_word("da'yu", "大雨");
    assert_eq!(milanime::engine::learned_usage_count("da'yu", "大雨"), 1);

    // 私密输入：写入吞掉，但已学排序照常读取。
    assert!(milanime::engine::set_learning_enabled(false));
    milanime::engine::reset();
    let snap = type_snapshot("da'yu");
    assert_eq!(snap.candidates.first().map(String::as_str), Some("大于"), "私密输入仍保留高频首位: {:?}", snap.candidates);
    assert_eq!(snap.candidates.get(1).map(String::as_str), Some("大雨"), "私密输入仍应保留读取排序: {:?}", snap.candidates);
    let (_, _) = milanime::engine::select_snapshot(1);
    assert_eq!(milanime::engine::learned_usage_count("da'yu", "大雨"), 1, "私密输入不得增加学习计数");
    assert!(milanime::engine::set_learning_enabled(true));

    milanime::engine::shutdown();
    assert!(milanime::engine::init(dir));
    assert_eq!(milanime::engine::learned_usage_count("da'yu", "大雨"), 1, "私密输入不得改写磁盘学习数据");
    milanime::engine::shutdown();
    let _ = std::fs::remove_dir_all(work);
}
