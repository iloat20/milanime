use std::path::Path;
use msime_engine::{Command, DictionaryAccess, FuzzyPinyinOptions, Session, SessionOptions, prepare_runtime_paths};
use msime_engine::test_support::prediction_words_for_test;

fn session(tag: &str, async_pred: bool) -> (Session, std::path::PathBuf) {
    let dict = Path::new(env!("CARGO_MANIFEST_DIR")).join("../app/src/main/assets/dict");
    let work = std::env::temp_dir().join(format!("milanime-nw-{}-{}", tag, std::process::id()));
    let _ = std::fs::remove_dir_all(&work);
    let paths = prepare_runtime_paths(&dict, &work.join("user"), &work.join("cache"), "eval-nw").unwrap();
    let _access = DictionaryAccess::try_session(&paths.user_data, &paths.dictionaries).unwrap().unwrap();
    let mut o = SessionOptions::new(paths);
    o.learning = true;
    o.next_word_prediction = true;
    o.fuzzy_pinyin = FuzzyPinyinOptions { rules: 0 };
    let mut s = Session::new(o).unwrap();
    s.set_async_prediction(async_pred);
    (s, work)
}

fn commit_huiyi(s: &mut Session) -> Vec<String> {
    for b in b"huiyi" { s.character(*b, false); }
    s.command(Command::CommitCandidate);
    for _ in 0..50 {
        s.poll_prediction();
        let snap = s.display_snapshot();
        if snap.prediction {
            return snap.candidates.iter().map(|c| c.word.to_string()).collect();
        }
        std::thread::sleep(std::time::Duration::from_millis(10));
    }
    panic!("联想未在 500ms 内就绪");
}

#[test]
fn meeting_prediction_is_complete_next_words_sync_and_async() {
    for (tag, is_async) in [("sync", false), ("async", true)] {
        let (mut s, work) = session(tag, is_async);
        let words = commit_huiyi(&mut s);
        for want in ["要求", "认为", "纪要", "记录", "制度", "服务", "系统"] {
            assert!(words.iter().any(|w| w == want), "{} 缺失 {}: {:?}", tag, want, words);
        }
        for bad in ["痪", "上", "室", "的", "室里"] {
            assert!(!words.iter().any(|w| w == bad), "{} 不应出现残片 {}: {:?}", tag, bad, words);
        }
        assert!(words.len() >= 12, "{} 联想过少: {:?}", tag, words);
        let _ = std::fs::remove_dir_all(work);
    }
}

#[test]
fn missing_nextword_index_falls_back_to_filtered_dictionary_continuation() {
    let dict = Path::new(env!("CARGO_MANIFEST_DIR")).join("../app/src/main/assets/dict");
    let work = std::env::temp_dir().join(format!("milanime-nw-fallback-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&work);
    let paths = prepare_runtime_paths(&dict, &work.join("user"), &work.join("cache"), "eval-nw-fallback").unwrap();
    // prepare_runtime_paths 已把资源复制到代次目录；删除该代次里的下一篇索引模拟旧数据包。
    let _ = std::fs::remove_file(paths.dictionary("msime-nextword.bin"));
    let _access = DictionaryAccess::try_session(&paths.user_data, &paths.dictionaries).unwrap().unwrap();
    let mut o = SessionOptions::new(paths);
    o.learning = false;
    o.next_word_prediction = true;
    o.fuzzy_pinyin = FuzzyPinyinOptions { rules: 0 };
    let mut s = Session::new(o).unwrap();
    let words = commit_huiyi(&mut s);
    assert!(words.iter().any(|w| w == "要求"), "回退仍应给完整下一词: {:?}", words);
    assert!(!words.iter().any(|w| w == "室里" || w == "上" || w == "室"), "回退仍要过滤残片: {:?}", words);
    let _ = std::fs::remove_dir_all(work);
}

#[test]
fn one_off_single_char_personal_pair_is_hidden() {
    let one = prediction_words_for_test("会议", "hui'yi", vec![("痪".to_string(), 1)], vec![]);
    assert!(one.iter().all(|w| w != "痪"), "单次单字词对不应展示: {:?}", one);
    let two = prediction_words_for_test("会议", "hui'yi", vec![("痪".to_string(), 2)], vec![]);
    assert!(two.iter().any(|w| w == "痪"), "重复两次的单字词对应保留: {:?}", two);
}
